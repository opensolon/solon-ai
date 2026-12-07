# solon-ai-harness-goal — 会话目标（/goal）

`solon-ai-harness` 的会话插件之一，提供「会话目标」能力：给定一个目标，插件按状态驱动一轮轮自动执行，直到**达成 / 预算耗尽 / 熔断阻塞**。

- 归属是**会话**，每会话最多一个 goal（单槽）；
- 状态以投影存放在会话快照中，随对话持久化，重启后仍在；
- 宿主从装配到运行期只接触一个类：`GoalExtension`；对外只交只读快照 `GoalSnapshot`。

包名：`org.noear.solon.ai.harness.extension.goal`（验证器在子包 `validate`）。本模块只依赖核心契约 `solon-ai-harness-core`，不依赖其它插件。

**两种时态**：同一份 goal 状态，用户可以从对话里改，也可以在界面上改。两种接法（L0 宿主骨架 / 自己接线 L1）下都有完整示例：

| 时态 | 用户在哪里操作 | L0 入口（`HarnessHost`，推荐） | L1 入口（直连引擎） | 本插件的入口 |
|---|---|---|---|---|
| 使用态 | 对话框 / IM 里输入 `/goal 让测试全绿` | `host.submit(tenant, sid, HarnessInput.of(text))`（3.3） | `engine.handle(HarnessInput.of(session, text))`（第五章） | `/goal` 命令（引擎内分派） |
| 管理态 | 任务面板里点「新建 / 编辑 / 暂停 / 删除」 | `host.admin(tenant).call(sid, GoalExtension.class, ...)`（3.4） | 宿主管理接口直接调门面（第六章） | `GoalExtension` 门面方法 |

之后每一轮由调度器驱动（后台态）：goal 将程序轮投递到引擎的 `ProgramInbox`。L0 由 `HarnessHost` 的通用 dispatcher 接入 `HostSink`；直连引擎时默认无头运行（4.4）。

相关文档：引擎构建与配置见 [core README](../solon-ai-harness-core/README.md)；L0 骨架见 [host README](../solon-ai-harness-host/README.md)；自己编排见 [ENGINE-L1.md](../solon-ai-harness-core/docs/ENGINE-L1.md)；服务端约定见 [SAAS.md](../solon-ai-harness-core/docs/SAAS.md)。

---

## 一、功能介绍

### 1.1 与 loop 的区别

| 维度 | goal（本模块） | loop（`solon-ai-harness-loop`） |
|---|---|---|
| 数量 | 每会话最多 1 个 | 每会话可多条 |
| 驱动方式 | 状态驱动：仍登记时，调度尝试结束后 5 秒再次到期 | 时间表驱动：间隔 / cron 独立触发 |
| 终止判据 | 模型声明完成并通过校验、预算（Token / 时长 / 轮次）、熔断 | 由任务定义决定 |
| 存储 | 会话快照投影（`session.goal`） | 独立任务文件 |
| 执行通道 | 共用引擎 `ProgramInbox`，程序轮来源为 `goal` | 共用引擎 `ProgramInbox`，程序轮来源为 `loop` |

### 1.2 状态机

`GoalStatus` 共 6 个值，转移只能经门面、命令或模型工具发生：

```mermaid
stateDiagram-v2
    [*] --> PURSUING: create / /goal 目标
    PURSUING --> PAUSED: pause / 用户停止会话（INTERRUPT_ALL）
    PAUSED --> PURSUING: resume
    PURSUING --> BLOCKED: goal_update(blocked) / 错误熔断
    BLOCKED --> PURSUING: resume
    PURSUING --> ACHIEVED: goal_update(complete) 通过闸门
    ACHIEVED --> PURSUING: 轮末复核无工具证据（退回）
    PURSUING --> BUDGET_LIMITED: Token 或时长预算耗尽
    PURSUING --> ITERATION_LIMITED: 轮次预算耗尽
    ACHIEVED --> [*]: remove
    BUDGET_LIMITED --> [*]: remove
    ITERATION_LIMITED --> [*]: remove
```

- 仅 `PURSUING` 可暂停；`PAUSED` / `BLOCKED` 可恢复；三个终态不可恢复、不可编辑，可清除或由新目标覆盖（`remove` 对任意状态都可用）。
- `BLOCKED` 的两个来源：模型主动 `goal_update(blocked)`，或异常分级熔断（见 1.5）。熔断后调度自动注销，`resume` 可续。

### 1.3 调度与每轮执行流程

调度由 `GoalScheduler` 完成：每个扩展实例**一个节拍 job**（`goal-<实例序号>:tick`，1 秒一拍），按到期顺序派发到有界线程池（`roundConcurrency`，缺省 4）；满额时顺延到下一拍。同一会话不并发，仍登记时从上一次调度尝试结束（含跳过）起计 5 秒再到期。`runNow = true` 时首轮立即到期，由节拍派发；否则等 5 秒。节拍 job 在第一个会话登记时注册、最后一个注销时移除。登记 / 注销维护状态来源下的活跃索引 `goal/active/`（供 `recover()` 使用）。

到期时先查归属：非持有节点不加载会话，按 `ownerProbeIntervalMs` 退避。持有节点只取已有会话（`getSessionOrNull`）；会话不存在、没有 goal 或 goal 已非活跃时注销该会话的调度，不会重建会话。

每轮的守卫顺序：

1. goal 不存在或状态非 `PURSUING` → 退出；
2. 会话已不存在、`engine.isIdle(session)` 为 false（占用、HITL 挂起或有用户积压）、仍有运行中的后台子任务，或会话状态检查失败 → 跳过，不计错误；
3. 取得会话级轮次守卫防重入，再确认仍是同一个活跃 goal；
4. 轮前依次检查时长、Token、轮次预算（上限为 0 表示不限）。时长或 Token 达上限时尝试投递一轮收尾总结；收尾后若仍为 `PURSUING`，转 `BUDGET_LIMITED`。轮次已达上限则直接转 `ITERATION_LIMITED`，不投递收尾轮。

普通轮次的流程：

1. `GoalPromptBuilder` 按 Token 剩余比例构建提示词：≥30% 完整引导、≥15% 且 <30% 精简、<15% 极简；未设 Token 预算时使用完整引导。提示词可根据停滞和错误记录加入相应提醒；
2. 清空上一轮的工具证据，将 `ProgramRound` 提交给引擎 `ProgramInbox` 并等待 `RoundResult`。程序轮忙时丢弃、不入积压；派发和受理时还会检查目标仍是同一个活跃 goal、没有运行中的后台子任务（见 4.4）；
3. 跳过不增加轮次、Token 或错误计数；轮次开始后的失败走错误分级（1.5）。正常结束或达到最大推理回合且有非空白最终回答时，记录文本、清零连续错误、轮次 +1、累计实际 Token，并计算执行指纹；若此时目标已被替换或暂停，不记这轮结果；
4. 复核完成证据（1.4）；确认达成则落盘并结束。否则先检查 Token，再检查轮次预算；Token 达上限时同样尝试收尾，轮次达上限不收尾。时长只在轮前检查；
5. 记账或状态变化通过内部 `commit` 写投影、调用 `updateSnapshot()` 并广播给监听器。

> 无进展检测只做提示：执行指纹 = `是否有工具调用 : 文本长度/200 : 行数/10`，与上一轮相同则停滞计数 +1，达到阈值后在提示词中要求模型换策略或声明阻塞，**不会自动熔断**。

### 1.4 完成判定的几道闸

`goal_update(complete)` 只是声明。工具内按顺序校验，任一不过即返回错误 JSON、状态不变：

| # | 闸门 | 不满足时的错误码 |
|---|---|---|
| 1 | goal 处于 `PURSUING` | `GOAL_NOT_ACTIVE` |
| 2 | 执行证据（提示性）：目标含执行型关键词且「上一轮已写入的证据」为 false 时提前拦截。由于每轮执行前证据会被置空，轮内通常放行 | `ACTION_EVIDENCE_REQUIRED` |
| 3 | TODO 联动：经 `engine.getTodoTalent().readTodo(cwd, sessionId)` 读取清单（cwd 为本轮会话工作目录），存在 `- [ ]` 或 `- [/]` 项则拒绝 | `TODO_UNFINISHED` |
| 4 | 验证器（`validatorEnabled = true` 时）：按目标文本匹配验证器链，在本轮会话工作目录下执行 | `VALIDATION_FAILED` |

全部通过后工具立即写入 `ACHIEVED`。**普通 goal 轮次成功结算时会再复核**：执行型目标如果没有成功的证据工具调用，`ACHIEVED` 退回 `PURSUING`，并在 `lastResult` 记录完成声明被拒绝的原因。证据来自同轮追踪中的非错误工具消息；排除 `goal_*`、子任务工具及记忆工具，不从回答文本或工具调用总数推断。收尾轮不走这段普通轮次复核。

执行型关键词（目标转小写后包含任一即为执行型）：

`create` `generate` `write` `implement` `modify` `edit` `fix` `add` `delete` `remove` `refactor` `build` `test` `run` `install` `configure` `deploy` `file` `生成` `创建` `新建` `编写` `写入` `修改` `编辑` `修复` `实现` `添加` `删除` `重构` `构建` `测试` `运行` `安装` `配置` `部署` `文件`

### 1.5 熔断规则

错误由核心 `ErrorClassifier` 分类（`SSL` / `NETWORK` / `HTTP_4XX` / `HTTP_5XX` / `TOOL_EXECUTION` / `OTHER`）。已暂停或被替换的目标忽略旧轮次的异常；其余执行异常记录错误类型与摘要（摘要截断到 200 字符后加省略号），然后：

1. goal 已非活跃或 Token 已超限 → 只落盘，不计数；
2. 连续错误数 +1；
3. 不可恢复错误（`SSL`、`HTTP_4XX`）连续同类 ≥ 2 次 → `BLOCKED`；
4. 任意类型连续同类 ≥ 3 次 → `BLOCKED`；
5. 连续错误数 ≥ `maxErrors`（缺省 3）→ `BLOCKED`；
6. 否则只落盘，由下一次到期重试（单一驱动源，不另行延迟补发）。

普通轮次成功记账时会清零连续错误与同类计数。

---

## 二、依赖

```xml
<dependency>
    <groupId>org.noear</groupId>
    <artifactId>solon-ai-harness-goal</artifactId>
    <version>${solon-ai.version}</version>
</dependency>
```

本模块传递依赖 `solon-ai-harness-core` 与 `solon-scheduling-simple`（调度使用 `JobManager`）。聚合包 `solon-ai-harness` 与宿主骨架 `solon-ai-harness-host` 已包含本模块；引入不等于装配，仍需在构建引擎时 `extensionAdd`（4.1）。

---

## 三、用 L0 时（HarnessHost）

用宿主骨架 `HarnessHost`（模块 `solon-ai-harness-host`）时，goal 的执行、恢复与输出都由骨架代办，宿主只做装配、呈现与鉴权。

### 3.1 骨架代办了什么

| 事项 | 骨架的做法 |
|---|---|
| 程序轮派发 | 首次绑定引擎时，`HarnessHost` 注册一个通用 dispatcher（注册名 `host`），将匹配的程序轮输入交给正常的 `submit` 链路。`Builder.programRuns(...)` 缺省开启，可用谓词限定会话；设为 `false` 时不注册 dispatcher，也不做下述恢复；没有匹配 dispatcher 的 goal 轮由引擎无头运行 |
| 重启恢复 | dispatcher 注册后调用 `goal.recover(...)`，按状态来源的 `goal/active/` 索引只恢复过滤命中的会话（只挂调度、不立即跑），索引读失败时后台退避重试 |
| 输出 | 与用户轮次共用呈现链：`HostSink#open`、`RunSink` 的流式回调以及 `HostSink#runFinished`。goal 轮的 `run.isProgram()` 为 true，`run.getProgramChannel()` 为 `GoalExtension.SOURCE_GOAL`（值为 `"goal"`，按常量比较），输入来源为 `InputOrigin.channel(GoalExtension.SOURCE_GOAL)`。不要在 `Builder.input` 里把来源改写成展示名，展示名在展示层转换 |
| 语言 | goal 将目标语言写入本轮输入；未指定时用引擎语言，再到全局默认语言。通过 `host.submit` 发 `/goal` 时可用 `HarnessInput.locale(...)` 指定用户语言；已有目标可用 `GoalPatch.locale(...)` 改语言（不调或传 null = 保持） |
| 轮次结算 | 引擎结算 `RoundResult`，goal 自行统计证据、Token、轮次及错误（见 1.3–1.5）。`HostSink` 看到的 `RunOutcome` 用于呈现，不是 goal 的结算输入 |
| 停止 | 用户停止会话（`host.interrupt`）先暂停 goal 并摘调度，再停流；程序停流（`RunHandle.cancel()`、`admin.interrupt(sid, CANCEL_STREAM)`）不改 goal 状态。取消的轮次不计错误 |
| 续发 | 配有 queue 时，宿主骨架在轮次收尾时续发用户积压；用户积压未清空时，goal 不会开启下一轮 |
| 管理态 | `host.admin(tenant).call(...)` 依次检查：`sessionId` 为空 → `INVALID`；扩展未装配 → `DISABLED`；非持有节点 → `NOT_OWNER`；会话不存在 → `NOT_FOUND`；成功后自动续发积压 |

### 3.2 宿主还要做什么

1. **构建期装配**：`HarnessEngine.Builder.extensionAdd(GoalExtension.builder()....build())`（4.1）。SERVER 模式下 build 之后不能再挂扩展。
2. **可选**：`GoalExtension.Builder.listener(...)` 或挂接后 `addListener` 推状态；`registerValidator` 加自定义验证器（4.5）。不用为 goal 单独接后台轮次。
3. **呈现后台轮次**：后台轮次没人在线等，在 `HostSink#runFinished` 里按 `run.isProgram()` 发通知；要流式展示就在 `open` 里返回 `RunSink`。
4. **管理接口先鉴权**：框架拿不到角色与租户成员关系，在控制器层鉴权后再调 `host.admin(tenant)`。

### 3.3 使用态示例：用户在对话里输入 `/goal`

`/goal` 只是一条普通输入，宿主不写任何 goal 专属代码：

```java
@Post
@Mapping("/chat/{tenant}/{sid}")
public Result<String> chat(String tenant, String sid, String text, Context ctx) {
    // text 例如："/goal --max-iterations 10 让测试全绿"、"/goal pause"、"/goal"
    SubmitResult r = host.submit(tenant, sid, HarnessInput.of(text)
            .origin(InputOrigin.of("web", userOf(ctx), sid, null)));
    switch (r.getDisposition()) {
        case REPLY:                                        // /goal 的回执（命令不开流）
            return Result.succeed(r.getReplyText());
        case DEFERRED:                                     // goal 的一轮正在跑：本轮结束后执行
            return Result.succeed("排队中（第 " + r.getBacklogPosition() + " 位）");
        case STARTED:                                      // 普通消息开出的一轮
            return Result.succeed(r.getRun().await(Duration.ofMinutes(5)).getResultText());
        default:
            ctx.status(r.httpStatus());
            return Result.failure(r.httpStatus(), r.getRejectDetail());
    }
}
```

推送型宿主（IM、WebSocket）不看返回值，回执从 `HostSink#reply(input, text)` 出、排队从 `deferred(input, position)` 出。之后每一轮的输出：

```java
final class GoalAwareSink implements HostSink {
    @Override
    public void reply(HostInput input, String text) {
        push(input.getSessionId(), text);                  // /goal 的回执
    }

    @Override
    public void runFinished(HostRun run, RunOutcome o) {
        if (run.isProgram() && GoalExtension.SOURCE_GOAL.equals(run.getProgramChannel()) && o.getResultText() != null) {
            push(run.getSessionId(), "[goal] " + o.getResultText());   // 后台轮次的结果
        }
    }
}
```

`push` 为宿主自有逻辑。达成、阻塞、预算耗尽等状态变化用监听器推（6.4）。

### 3.4 管理态示例：任务面板上的按钮

与 [host README §5.1](../solon-ai-harness-host/README.md) 同一写法：先鉴权，再经 `host.admin(tenant).call(...)` 调门面。

```java
@Controller
@Mapping("/admin/{tenant}/{sid}/goal")
public class GoalAdminController {
    @Inject
    HarnessHost host;
    @Inject
    Authz authz;                                                    // 你的鉴权

    private SessionAdmin admin(String action, String tenant, String sid, Context ctx) {
        authz.require(action, tenant, userOf(ctx), sid);
        return host.admin(tenant);
    }

    static <T> Result<T> reply(HarnessResult<T> r, Context ctx) {
        if (r.isOk()) {
            return Result.succeed(r.getValue());
        }
        ctx.status(r.httpStatus());                                 // 粗码自带状态码
        return Result.failure(r.httpStatus(), r.getReasonOrCode());
    }

    @Get
    @Mapping("")
    public Result<GoalSnapshot> get(String tenant, String sid, Context ctx) {
        return reply(admin("goal.read", tenant, sid, ctx)
                .call(sid, GoalExtension.class, (goal, s) -> HarnessResult.ok(goal.get(sid))), ctx);
    }

    @Post
    @Mapping("create")
    public Result<GoalSnapshot> create(String tenant, String sid, String objective, int maxIterations, Context ctx) {
        return reply(admin("goal.write", tenant, sid, ctx)
                .call(sid, GoalExtension.class, (goal, s) ->
                        goal.create(sid, GoalSpec.of(objective).maxIterations(maxIterations))), ctx);
    }

    @Post
    @Mapping("update")
    public Result<GoalSnapshot> update(String tenant, String sid, String objective, Context ctx) {
        SessionAdmin admin = admin("goal.write", tenant, sid, ctx);
        // 停在跑轮次走骨架（只停当前轮、保留排队）；不要用 INTERRUPT_ALL，那会清空用户的排队
        return reply(admin.call(sid, GoalExtension.class, (goal, s) -> goal.update(sid,
                GoalPatch.create().objective(objective),
                () -> admin.interrupt(sid, InterruptMode.CANCEL_STREAM))), ctx);
    }

    @Post
    @Mapping("pause")
    public Result<Void> pause(String tenant, String sid, Context ctx) {
        return reply(admin("goal.write", tenant, sid, ctx)
                .call(sid, GoalExtension.class, (goal, s) -> goal.pause(sid)), ctx);
    }

    // resume / trigger / remove 同理：goal.resume(sid)、goal.trigger(sid)、goal.remove(sid)

    @Post
    @Mapping("stop")
    public Result<Boolean> stop(String tenant, String sid, Context ctx) {
        // goal 面板的「立即停止」：先暂停 goal，再停会话当前流，保留用户排队的消息（6.8）。
        // 对话框里的通用「停止」只调 host.interrupt(tenant, sid) 即可，它自己会暂停 goal（并清排队、写取消消息）
        SessionAdmin admin = admin("goal.write", tenant, sid, ctx);
        admin.call(sid, GoalExtension.class, (goal, s) -> goal.pause(sid));  // 非 PURSUING 时 CONFLICT，不影响停流
        return reply(admin.interrupt(sid, InterruptMode.CANCEL_STREAM), ctx); // 只停当前轮，保留排队
    }
}
```

界面动作与门面的对照、结果码见 6.1；状态推送见 6.4。

---

## 四、装配与两种时态

L0 与 L1 的扩展装配相同。4.4 说明共用的后台轮次链路；第五、六章展示直连引擎（L1）时的使用态和管理态写法。

### 4.1 最小装配

```java
GoalExtension goal = GoalExtension.builder().build();

HarnessEngine engine = HarnessEngine.of("/data/work", ".solon/")
        .sessionProvider((id, parentId, create) -> create
                ? sessions.computeIfAbsent(id, InMemoryAgentSession::of)
                : sessions.get(id)) // sessions 是宿主持有的并发会话表；仅在允许创建时建会话
        .modelAdd(chatConfig)
        .defaultModel("deepseek")
        .extensionAdd(goal)              // 构建期挂接：onAttach 内装配运行态、调度、/goal 命令与模型工具
        .build();
```

运行期挂接（仅 `runtimeMutable` 时可用，即 STANDALONE 缺省；SERVER 模式 build 之后调用抛 `IllegalStateException`）：

```java
GoalExtension goal = engine.addExtensionIfAbsent(GoalExtension.builder().build()); // 按类型幂等，同类已挂载时返回已有实例
```

装配完成后两种时态都已可用：用户输入 `/goal ...` 会被引擎识别（使用态），宿主也可对已有会话调用 `goal.create(...)`（管理态）。没有接入程序轮 dispatcher 时，引擎仍可无头运行 goal；轮次照常进入会话执行链并更新 goal 状态，但不经 `HostSink` 向渠道推送。

需要 Solon 容器提供 `JobManager`（`solon-scheduling-simple` 已启动）；取不到且未显式 `jobManager(null)` 时会打印 warn：goal 只存不跑。

### 4.2 Builder 全配置

```java
GoalExtension goal = GoalExtension.builder()
        .budget(70, 85)            // 预算提示阈值：警告% / 紧急%
        .stagnation(3)             // 连续无进展多少轮注入进展质疑
        .maxErrors(3)              // 连续错误多少次熔断
        .validatorEnabled(true)    // 完成前验证（验证器在本轮会话工作目录下执行）
        .roundConcurrency(4)       // 本实例调度线程池的轮次并发上限
        .ownerProbeIntervalMs(15_000L) // 非持有节点的租约探测间隔
        .jobManager(JobManager.getInstance()) // 缺省即取此单例；显式 null = 关闭调度
        .listener((sid, t, removed) -> log.info("goal {} -> {}", sid, t.getStatus()))
        .build();
// 再交给 HarnessEngine.Builder.extensionAdd(goal)
```

调度 job 名带实例序号前缀（`goal-<序号>:tick`）：`JobManager` 是 JVM 单例，同名 job 已存在时会静默沿用旧 job，插件按扩展实例自动生成进程内唯一的前缀，宿主无需传标识；job 不跨重启、名字不落盘。

测试中不依赖 Solon 容器、也不让 goal 自动推进：

```java
GoalExtension ext = GoalExtension.builder().jobManager(null).build(); // 显式关闭调度，不打 warn
HarnessEngine engine = HarnessEngine.of(workspace, home)
        .sessionProvider((id, parentId, c) -> c ? sessions.computeIfAbsent(id, InMemoryAgentSession::of) : sessions.get(id))
        .extensionAdd(ext)
        .build();

engine.getSession("s1"); // 示例显式创建会话；goal 门面只取不建
HarnessResult<GoalSnapshot> r = ext.create("s1", GoalSpec.of("目标").runNow(false));
assert r.isOk();
assert ext.hasScheduler() == false;   // 不会自动推进
assert ext.hasActiveGoals() == false; // 无调度器时恒为 false
```

### 4.3 两种时态

```mermaid
flowchart LR
    subgraph 使用态
        U1["对话框 / IM 输入"] --> H["engine.handle<br/>受理判定 + 分派"] --> C["/goal 命令"]
    end
    subgraph 管理态
        U2["任务面板按钮"] --> API["宿主管理接口"]
    end
    C --> G[("GoalExtension<br/>会话里的 goal")]
    API --> G
    G --> S["调度器（1 秒节拍，轮间隔 5 秒）"] --> E["submitProgram → ProgramInbox"]
    E --> D["宿主通用 dispatcher 或引擎无头运行"] --> R["统一受理与执行"]
    R -->|RoundResult| G
    G -. 监听器 .-> P["推送到界面 / 渠道"]
```

| 对比项 | 使用态 | 管理态 |
|---|---|---|
| 用户动作 | 在对话中输入 `/goal 目标`、`/goal pause` 等 | 在任务面板里新建、编辑、暂停、恢复、立即执行、清除 |
| 宿主入口 | 统一输入入口：`engine.handle(HarnessInput)` | 宿主自己的管理接口，直接调门面 |
| 是否经过 `handle` 受理判定 | 是：goal 的一轮正在跑时，`/goal ...` 由引擎入积压，返回 `DEFERRED` | 否：随时可调，门面自己保证时序（如 `update` 先停流再改写） |
| 本插件入口 | `GoalCommand`（引擎内分派，宿主不用注册） | `create` / `get` / `update` / `pause` / `resume` / `trigger` / `remove` |
| 结果怎么返回 | 回执文本：`outcome.getCommandOutput()` | 读取返回 `GoalSnapshot` 或 null；写操作返回 `HarnessResult` |
| 只有这一态能做的 | — | 编辑目标与预算（`update`）、立即跑一轮（`trigger`）、`runNow(false)`、`displayObjective` |

两种时态操作的是**同一份状态**：对话里 `/goal` 建的目标会出现在任务面板里；面板上暂停后，对话里 `/goal` 打印的也是 `PAUSED`。之后两种创建方式共用同一条程序轮链路（4.4）。

### 4.4 程序轮次：每一轮怎么跑、输出回到哪

goal 调用 `engine.submitProgram(session, round)` 提交来源为 `goal` 的 `ProgramRound`，并等待引擎返回的 `CompletableFuture<RoundResult>` 结算。同一会话的待派发项使用 `goal` 合并键；goal 显式使用 `ProgramRound.WhenBusy.DROP`，不把忙时错过的 goal 轮排到日后补跑。派发时才装配程序轮输入（包含本轮提示词和语言），受理时还检查输入是否仍有效。

- **使用 `HarnessHost`**：骨架的通用 dispatcher 将程序轮输入送进正常的 `submit` 链，宿主按 3.3 用 `HostSink` 呈现，不参与 goal 结算。
- **直连引擎**：没有匹配的 dispatcher 时，引擎按 `ProgramRound.WhenUnclaimed.RUN_HEADLESS` 无头运行，不走宿主呈现链。goal 的状态和结果仍可经 `goal.get(sid)` 或 `GoalListener` 读取。
- **自定义宿主**：需要呈现程序轮时，可用引擎的 `addProgramDispatcher` 将收到的原始 `HarnessInput` 送进宿主共用的 `handle` 和开流链路。不要重建输入：原输入带有引擎用于受理和结算的派发凭据。无需为 goal 单建入口或回传 goal 结果。

### 4.5 自定义验证器

```java
goal.registerValidator(
        cond -> cond.contains("lint"),                  // 入参为已转小写的目标文本
        (condition, workDir) -> runLint(workDir)        // 目标原文 + 本轮会话工作目录（可能为 null）
                ? ValidationResult.passed()
                : ValidationResult.failed("lint 未通过"));
```

`workDir` 取自本轮工具上下文的 `__cwd`，取不到时用 `engine.getSessionCwd(session)`。它可以不是引擎工作区（例如桌面端 goal 把会话目录设为目标项目），验证器应以它为准，不要自行读取 `engine.getWorkspace()`。

同一目标命中多个验证器时按注册顺序 AND 执行，首个失败即返回；无命中时用 `NoopValidator`（恒通过并打 warn）。`registerValidator` 同样须在挂接后调用；matcher 或 validator 为 null 时忽略。

---

## 五、使用态：用户在对话中输入（自己接线，L1）

5.1、5.2 的命令语法与边界对 L0 同样适用；5.3 展示直连 `engine.handle` 的写法，L0 写法见 3.3。

### 5.1 用户能输入什么

```
/goal                                   # 打印当前目标状态
/goal 修复登录模块的鉴权缺陷             # 创建并立即调度首轮
/goal --max-tokens 2000 --max-iterations 10 让测试全绿
/goal --max-duration 30m 重构订单模块    # 单位 s / m / h；纯数字按分钟
/goal pause | resume | clear
/goal -- pause the build                 # 转义：正文以子命令词开头
```

| 形式 | 行为 |
|---|---|
| `/goal` | 打印状态（Status / Iteration / Tokens / Elapsed / Last）；无目标时打印用法 |
| `/goal <objective>` | 创建并立即调度首轮；已有非终态 goal 时打印 WARN 与当前目标 |
| `/goal pause` | 暂停（大小写不敏感） |
| `/goal resume` | 恢复 |
| `/goal clear` | 清除（别名 `remove`） |

子命令只在**恰好一个参数**时生效：`/goal pause the build` 是目标正文，不是暂停。

| flag | 类型 | 映射 |
|---|---|---|
| `--max-tokens N` | long | `GoalSpec.maxTokens(N)` |
| `--max-duration 30m` | 时长，单位 `s` / `m` / `h`，纯数字按分钟 | `GoalSpec.maxDurationMs(...)` |
| `--max-iterations N` | int | `GoalSpec.maxIterations(N)` |

格式为 `--key value`（空格分隔，与 `/loop --every 5m` 同口径）；旧写法 `--key:value` 仍可用。未知 key 打印 `Unknown flag` 并跳过；缺值、数值非法或正文为空时打印错误与 Usage。`--` 之后的全部参数按正文处理。非 `--` 开头的参数按空格拼成目标正文。命令解析出 `GoalSpec` 后调用与管理态门面相同的 `create` 路径，`pause` / `resume` / `clear` 直接转调扩展方法。

回执（英文，来自 `GoalCommand`）：

| 情形 | 回执 |
|---|---|
| 创建成功 | `Goal registered:`，随后列出 `Objective`、设置了的预算，以及 `State: saved with this conversation` |
| 已有非终态 goal | `WARN: 当前会话已有进行中的 Goal，请先清除后再创建`，`Active: <当前目标>`，`Use /goal clear first to replace the goal.` |
| 正文为空 / 数值非法 | 错误信息 + `Usage: /goal [--max-tokens N] [--max-duration 30m] [--max-iterations N] <objective>` + 示例 |
| `pause` / `resume` / `clear` | `Goal paused.` / `Goal resumed.` / `Goal cleared.`；无 goal 时 `No goal in this session.`；状态不允许时 `Cannot pause/resume goal in state: <状态>` |

目标创建之后，模型在每一轮里通过 `goal_get` / `goal_update` 两个工具查看进度、声明完成或阻塞（见 7.8）。模型**不能**创建目标：工具只在会话已有非终态 goal 时可见。

### 5.2 命令的边界

| 项 | 说明 |
|---|---|
| 注册 | `GoalExtension#onAttach` 自动注册（幂等），宿主不用注册 |
| 会话 | 作用于本次输入所在会话 `input.getSession()` |
| 结局 | 命令实际执行后返回 `REPLY`：只查目标、建目标或改状态并回执，**不在本次 `handle` 里开流**；后续轮次由调度器驱动 |
| 渠道 | `terminalOnly() == false`，Web / IM / 桌面可用 |
| 忙态 | `runnableWhenBusy()` 为缺省 `false`：任务（含 goal 自己的一轮）运行中输入的 `/goal ...`，`engine.handle` 由引擎入积压并返回 `DEFERRED`；没装 queue 时返回 `REJECTED("busy")` |
| 开关 | `engine.setExtensionEnabled(goal, false)` 后命令回执 `/goal 已停用。发送 /help 查看可用命令。` |
| 回执格式 | 缺省缓冲式命令上下文会去掉 ANSI 颜色，回执从 `outcome.getCommandOutput()` 取回 |

### 5.3 宿主接入：直连引擎（L1）

下面使用 4.1 已装配 goal 的引擎。`/goal` 走普通输入入口；回执只表示本次命令已处理，之后的程序轮不需要宿主发起或等待。

```java
AgentSession session = engine.getSession("demo"); // 示例显式打开会话
String sid = session.getSessionId();

goal.addListener((sessionId, snapshot, removed) -> {
    if (sid.equals(sessionId)) {
        System.out.println(removed ? "goal 已清除" : snapshot.toMap());
    }
});

InputOutcome outcome = engine.handle(HarnessInput.of(session,
        "/goal --max-iterations 10 让测试全绿"));
switch (outcome.getKind()) {
    case REPLY:
        System.out.println(outcome.getCommandOutput());
        break;
    case DEFERRED:
        System.out.println("排队中，第 " + outcome.getBacklogPosition() + " 位");
        break;
    case REJECTED:
        System.out.println(outcome.getRejectDetail());
        break;
    default:
        outcome.discard(); // 示例不处理其它结局；若有未执行的请求则释放占位
}
```

此写法不接 dispatcher：后续 goal 轮由引擎无头执行，监听器看到的是状态快照，不是流式输出。需要流式呈现或自动续发用户积压时，推荐使用第三章的 `HarnessHost`；自己接线时，积压续发属于宿主共用的输入生命周期，不是 goal 的扩展点。L1 重启恢复见 6.5。

### 5.4 使用态要点

1. **命令立目标，调度器投递轮次**：`/goal <目标>` 与管理态的 `goal.create(...)` 共用创建路径；命令缺省 `runNow = true`，首轮立即到期，由节拍异步派发。忙、待审批、用户积压或运行中的后台子任务都会让调度跳过；goal 仍活跃且登记时，下次到期再试。
2. **区分程序轮与用户积压**：goal 轮忙时丢弃，不排队；用户在 goal 轮期间发来的 `/goal pause` 等输入，按普通输入规则受理（装了 queue 且允许排队时返回 `DEFERRED`）。积压未清空前 goal 不会开启下一轮。
3. **想立刻停下当前一轮**：`/goal pause` 只阻止下一轮，不打断正在跑的这一轮。用户停止会话（`/interrupt`、`engine.interrupt(session, InterruptMode.INTERRUPT_ALL)`）会先暂停 goal 再停流；只停当前轮、保留排队见 6.8 第 3 条。修改目标用管理态 `goal.update(...)`（6.3）。
4. **单槽冲突在回执里**：已有非终态 goal 时命令只回执 `WARN`；管理态 `create` 返回 `HarnessResult.Code.CONFLICT`。
5. **审批挂起不记作已完成一轮**：当程序轮结算为 `SUSPENDED` 时，goal 跳过记账；审批待处理时会话不空闲。仍走引擎的审批输入（`input.hitl(...)`）和续流（`input.resume(true)`）处理，调度在会话重新空闲后才可能开启下一轮。

---

## 六、管理态：用户在界面上操作（自己接线，L1）

管理态不经过 `handle`：界面上的每个按钮对应一个宿主接口，接口直接调用 `GoalExtension` 门面。状态变化经监听器推回界面。门面不经受理、不校验作用域（只查会话归属），多租户的管理接口先自行鉴权。

6.1 的对照表、6.3 之后的语义对 L0 同样适用；6.2 的控制器是直连引擎的写法，L0 下用 3.4（经 `host.admin`，成功后自动续发积压）。

### 6.1 界面动作与门面对照

| 界面动作 | 门面调用 | 成功返回 | 失败时（建议的 HTTP 映射） |
|---|---|---|---|
| 查看当前目标 | `goal.get(sid)` | `GoalSnapshot`，用 `toMap()` 渲染 | 会话或目标不存在返回 null |
| 新建目标 | `goal.create(sid, GoalSpec...)` | `OK`，值为 `GoalSnapshot` | `NOT_FOUND`（会话不存在）→ 404；`CONFLICT`（已有非终态 goal）→ 409；`INVALID`（规格不合法）→ 400 |
| 编辑目标与预算 | `goal.update(sid, GoalPatch..., stopper)` | `OK`，值为修改后的快照 | `NOT_FOUND` → 404；`CONFLICT`（终态、停稳超时，后者可重试）→ 409；`INVALID`（补丁不合法）→ 400 |
| 暂停 | `goal.pause(sid)` | `OK` | `NOT_FOUND`：无 goal；`CONFLICT`：状态不是 `PURSUING` |
| 恢复 | `goal.resume(sid)` | `OK`（调度启用时重挂，首轮立即到期） | `NOT_FOUND`；`CONFLICT`：状态不是 `PAUSED` / `BLOCKED` |
| 手动尝试一轮 | `goal.trigger(sid)` | `OK`（异步发起，仍受轮次守卫约束，不表示已运行） | `NOT_FOUND`；`CONFLICT`：非活跃；`DISABLED`：扩展已停用 |
| 清除 | `goal.remove(sid)` | `OK` | `NOT_FOUND`：无 goal |

每个会话永远只有一个 goal，门面一律按 `sessionId` 定位，不需要任务 id。写方法统一返回 `HarnessResult<T>`（core 的 `org.noear.solon.ai.harness.HarnessResult`），业务失败只用结果码表达、不抛异常；多节点部署时非持有节点返回 `NOT_OWNER`（`getOwner()` 为持有者）。门面只取已有会话（`getSessionOrNull`），不会把不存在的会话建出来。

### 6.2 完整示例：管理接口（L1）

```java
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.HarnessResult;
import org.noear.solon.ai.harness.extension.goal.GoalExtension;
import org.noear.solon.ai.harness.extension.goal.GoalPatch;
import org.noear.solon.ai.harness.extension.goal.GoalSnapshot;
import org.noear.solon.ai.harness.extension.goal.GoalSpec;
import org.noear.solon.annotation.*;
import org.noear.solon.core.handle.Result;

import java.util.Map;

@Controller
@Mapping("/admin/goal")
public class GoalAdminController {
    @Inject
    HarnessEngine engine;

    private GoalExtension goal() {
        return engine.getExtension(GoalExtension.class)
                .orElseThrow(() -> new IllegalStateException("goal extension not attached"));
    }

    /** 门面只用结果码表达失败；粗码自带建议的 HTTP 状态码（NOT_FOUND 404 / CONFLICT 409 / INVALID 400 / DISABLED 503 / NOT_OWNER 307） */
    private static <T> Result<T> toHttp(HarnessResult<?> r) {
        if (r.isOk()) {
            return Result.succeed();
        }
        return Result.failure(r.httpStatus(), r.getReasonOrCode());
    }

    @Get
    @Mapping("get")
    public Result<Map<String, Object>> get(@Param("sessionId") String sessionId) {
        GoalSnapshot snapshot = goal().get(sessionId);   // 会话不存在或无目标都为 null，不会新建会话
        return Result.succeed(snapshot == null ? null : snapshot.toMap());
    }

    @Post
    @Mapping("create")
    public Result<String> create(@Param("sessionId") String sessionId,
                                 @Param("objective") String objective,
                                 @Param(value = "maxTokens", required = false) Long maxTokens,
                                 @Param(value = "maxDurationMs", required = false) Long maxDurationMs,
                                 @Param(value = "maxIterations", required = false) Integer maxIterations) {
        HarnessResult<GoalSnapshot> r = goal().create(sessionId, GoalSpec.of(objective)
                .maxTokens(maxTokens == null ? 0L : maxTokens)            // 0 = 不限制
                .maxDurationMs(maxDurationMs == null ? 0L : maxDurationMs)
                .maxIterations(maxIterations == null ? 0 : maxIterations));
        return r.isOk() ? Result.succeed(r.getValue().getId()) : toHttp(r);
    }

    @Post
    @Mapping("update")
    public Result<Map<String, Object>> update(@Param("sessionId") String sessionId,
                                              @Param(value = "objective", required = false) String objective,
                                              @Param(value = "maxTokens", required = false) Long maxTokens,
                                              @Param(value = "maxDurationMs", required = false) Long maxDurationMs,
                                              @Param(value = "maxIterations", required = false) Integer maxIterations) {
        HarnessResult<GoalSnapshot> r = goal().update(sessionId,
                GoalPatch.create()                       // null = 保持原值，请求参数可原样传入
                        .objective(objective)
                        .maxTokens(maxTokens)
                        .maxDurationMs(maxDurationMs)
                        .maxIterations(maxIterations),
                null);                                   // null = InterruptMode.CANCEL_STREAM；流式前端可传自己的停流动作
        return r.isOk() ? Result.succeed(r.getValue().toMap()) : toHttp(r);
    }

    @Post
    @Mapping("pause")
    public Result<Void> pause(@Param("sessionId") String sessionId) {
        return toHttp(goal().pause(sessionId));
    }

    @Post
    @Mapping("resume")
    public Result<Void> resume(@Param("sessionId") String sessionId) {
        return toHttp(goal().resume(sessionId));
    }

    @Post
    @Mapping("trigger")
    public Result<Void> trigger(@Param("sessionId") String sessionId) {
        return toHttp(goal().trigger(sessionId));
    }

    @Post
    @Mapping("remove")
    public Result<Void> remove(@Param("sessionId") String sessionId) {
        return toHttp(goal().remove(sessionId));
    }
}
```

### 6.3 编辑：update 与停流时序

goal 为 `PURSUING` 时，`update` 的固定时序：暂停并摘调度 → 执行 `stopper`（null 时用 `engine.interrupt(session, InterruptMode.CANCEL_STREAM)`；`stopper` 抛异常只记日志）→ 最多等 2 秒让旧轮次停稳 → 改写（一次落盘、一次广播）→ 恢复（调度启用时重挂，首轮立即到期）。goal 为 `PAUSED` / `BLOCKED` 时只改写、不改状态、不调用 `stopper`。非终态 goal 的补丁为空时直接返回当前快照。

流式前端需要在停流时推一个终态帧，就传自己的 `stopper`：

```java
goal.update(sid, GoalPatch.create().objective(newPrompt), () -> {
    engine.interrupt(engine.getSessionOrNull(sid), InterruptMode.CANCEL_STREAM); // 停掉在跑轮次
    pushFinalFrame(sid);                              // 渠道侧收尾（宿主自有）
});
```

`stopper` 里不要用 `InterruptMode.INTERRUPT_ALL`：它会回调各扩展的 `onSessionInterrupt`，顺带清空 queue 里用户排队的消息。

### 6.4 状态推送：监听器

界面需要实时看到状态（每轮的轮次、Token、达成、阻塞），用监听器推送，不必轮询：

```java
goal.addListener((sessionId, task, removed) -> {
    Map<String, Object> row = task.toMap();   // removed=true 时为清除前的快照
    row.put("removed", removed);              // toMap 返回新的可变 Map，可追加宿主字段
    pushToClient(sessionId, row);
});
```

监听器在每次状态变化后回调（含两种时态触发的变化与调度轮次的结果），抛异常只记 debug 日志，不影响状态流转。快照创建后不随运行态变化，需要最新值时重新 `get`。状态事实也可经引擎读取（不受开关影响）：

```java
GoalStatus st = engine.status(session).get(GoalExtension.STATUS_GOAL); // 无 goal 为 null
```

### 6.5 重启恢复：recover

调度只在内存，重启后需恢复。`recover` 只挂调度，**不立即跑**；无调度器或扩展停用时返回 0。按索引恢复时跳过已登记的会话，过期索引项在到期检查时清理。也可自行枚举会话，按读取到的活跃状态登记：

```java
// 推荐：按状态来源下的活跃索引 goal/active/ 恢复，无需宿主枚举会话
// （已不存在或已非活跃的会话在首次到期时自动注销；非持有节点按租约探测间隔退避）
// 列表读失败抛 IOException：那是「这次没读到」而不是「没有活跃 goal」，要退避重试（读失败当成空会把恢复静默丢掉）
try {
    int n = goal.recover();
} catch (IOException e) {
    // 退避后重试；期间 goal 仍在会话快照里，不会丢
}

// 或：只恢复本入口负责的会话（HarnessHost 就是按 programRuns 的谓词这样调）
int k = goal.recover(sid -> sid.startsWith("web-"));

// 或：宿主自己枚举会话
int m = goal.recover(listSessionIds(), sid -> {
    AgentSession s = engine.getSessionOrNull(sid);
    if (s != null) {
        return engine.status(s).get(GoalExtension.STATUS_GOAL);
    }
    // 会话尚未实例化：轻读快照里的投影
    return GoalProjection.statusOf(loadSnapshotContext(sid));
});
```

`listSessionIds` / `loadSnapshotContext` 为宿主自有逻辑；`statusReader` 返回 null 或抛异常按无 goal 处理。

### 6.6 历史数据迁移：GoalProjection

```java
FlowContext context = session.getContext();

// 读
GoalProjection p = GoalProjection.from(context);           // 无 goal / 非 Map / 缺或非法 status → null
if (p != null && p.isActive()) {
    long used = p.getConsumedTokens();
}
GoalStatus status = GoalProjection.statusOf(context); // 只要状态

// 写：字段集合由 harness 定义，调用方只填值
GoalProjection.builder()
        .goalId(oldId)
        .objective(oldObjective)
        .statusName(oldStatusName)  // 非法名不抛异常，getStatus() 为 null
        .consumedTokens(oldUsed)
        .maxTokens(oldMax)
        .maxIterations(oldMaxIter)
        .currentIteration(oldIter)
        .startEpochMs(oldStart)
        .build()
        .writeTo(context);          // 覆盖写入，不落盘
session.updateSnapshot();           // 由调用方决定是否落盘
```

注意：status 为 null 的投影在读取时会被视为「无 goal」；运行态在首次访问后缓存于 `attrs()`，迁移应在该会话首次访问 goal 之前完成。

### 6.7 开关

```java
engine.setExtensionEnabled(goal, false); // 关闭模型工具与 /goal 命令，并停止全部调度
engine.setExtensionEnabled(goal, true);  // 重新开启（不会自动重挂已有 goal 的调度）
```

关闭会清空调度登记并取消调度线程尚在等待的投递，但不主动停止已经开出的流，活跃索引保留。重新开启后，活跃 goal 可经 `recover` / `trigger` 重挂调度；暂停或阻塞的 goal 则用 `resume`。

### 6.8 管理态要点

1. **会话只取不建**：门面按 sessionId 经 `engine.getSessionOrNull` 取会话，不存在时 `get` 返回 null、写方法返回 `NOT_FOUND`，不会把外部传入的 ID 建成新会话；宿主仍需做自己的用户归属校验。
2. **不需要判忙**：管理接口随时可调。会话忙时 `create` 照常建目标，首轮由调度器等到会话空闲再跑；`update` 自己负责停流与等待。
3. **立即停下当前一轮**：分两种场景。
   - **用户停止整个会话**（对话里的通用「停止」按钮）：只调一次 `engine.interrupt(session, InterruptMode.INTERRUPT_ALL)`（L0 为 `host.interrupt(tenant, sid)`）。引擎在停流之前回调本插件的 `onSessionInterrupt`，把 `PURSUING` 的 goal 暂停并摘调度，同时清掉排队、写入取消消息。之后用 `goal.resume(sid)` 恢复。
   - **暂停 goal 并停当前流、保留用户排队**（goal 面板的「立即停止」）：`pause` 只阻止后续调度，`CANCEL_STREAM` 只停当前流，不改 goal 状态，也不按轮次来源筛选。**先 `goal.pause(sid)`，再停流**（与 `update` 内部顺序相同），以免只停流后活跃 goal 又到期。取消不计错误；目标已暂停时也不记旧轮次的结果或异常。

   ```java
   goal.pause(sid);                                                       // 非 PURSUING 时 CONFLICT，不影响下一步
   engine.interrupt(engine.getSessionOrNull(sid), InterruptMode.CANCEL_STREAM);
   ```

   用 L0 时写法见 3.4 的 `stop`（停流改为 `admin.interrupt`，宿主的终态与取消屏障才会生效）。
4. **终态不能编辑或恢复**：`ACHIEVED` / `BUDGET_LIMITED` / `ITERATION_LIMITED` 不可 `update` 或 `resume`；可清除，也可直接 `create` 覆盖。
5. **列表与 loop 混排**：`GoalSnapshot.toMap()` 只输出 goal 自己的字段（`id`、`type = "GOAL"`、`prompt`、`running`、`currentIteration`、预算与 `goal` 子对象），不再带 loop 的 `enabled` / `intervalMinutes` / `runNow` / `cancelled`；混排列表需要这些列时由宿主补齐。分流时用 `goal.get(sid)` 取快照，比较行 id 是否等于 `getId()`，是则走 goal 门面，否则走 loop。
6. **删除会话先调 `engine.removeSession`**：它回调 `onSessionRemove` 注销该会话的调度登记；如果到期才发现会话不存在，也会注销登记，不会重建会话。

---

## 七、配置说明

### 7.1 GoalExtension.Builder

| 选项 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `budget(warningPercent, criticalPercent)` | `int, int` | `70, 85` | 预算提示阈值；已用比例 ≥ 警告%（且未达紧急）时提示词附「预算提示」，≥ 紧急% 时附「紧急」提示 |
| `stagnation(threshold)` | `int` | `3` | 连续无进展轮数达到该值后注入进展质疑段 |
| `maxErrors(count)` | `int` | `3` | 连续错误达到该值转 `BLOCKED` |
| `validatorEnabled(enabled)` | `boolean` | `true` | 是否执行完成前验证（第 4 道闸） |
| `defaultValidators(enabled)` | `boolean` | 按引擎模式：STANDALONE 注册、SERVER 不注册 | 是否注册内置的构建 / 测试验证器（会执行真实命令） |
| `validatorPolicy(policy)` | `ValidatorPolicy` | 按引擎模式：STANDALONE `FAIL_OPEN`、SERVER `FAIL_CLOSED` | 验证「无法判定」（超时 / 执行失败）时放行还是拒绝 |
| `validatorTimeoutMs(timeoutMs)` | `int` | `180000` | 内置验证命令超时，超时后整树终止并返回「无法判定」；必须 > 0 |
| `roundConcurrency(n)` | `int` | `4` | 本扩展实例由节拍派发的轮次并发上限；必须 ≥ 1；引擎池里每个引擎各有一份 |
| `ownerProbeIntervalMs(ms)` | `long` | `15000` | 非持有节点的租约探测间隔，最小为一个节拍（1 秒） |
| `jobManager(jobManager)` | `IJobManager` | `JobManager.getInstance()` | 显式传 null = 关闭调度；未显式设置且取不到时 warn |
| `listener(l)` | `GoalListener` | 无 | 预注册生命周期观察者 |
| `build()` | — | — | 构造 `GoalExtension`（构造器私有，只能经 builder） |

挂接扩展时按 `defaultValidators` 的生效值决定是否注册内置验证器；验证目录在调用完成工具时确定。

### 7.2 GoalSpec（创建参数）

入口 `GoalSpec.of(objective)`：正文 null 或空白抛 `IllegalArgumentException("goal objective must not be empty")`，正文会被 `trim`。

| 字段 / 方法 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `objective`（`of`） | `String` | 必填 | 目标正文 |
| `maxTokens(long)` | `long` | `0` | Token 预算，0 = 不限制，负数按 0 |
| `maxDuration(Duration)` | `Duration` | `0` | 时长预算，null = 不限制 |
| `maxDurationMs(long)` | `long` | `0` | 时长预算毫秒，0 = 不限制，负数按 0 |
| `maxIterations(int)` | `int` | `0` | 轮次预算，0 = 不限制，负数按 0 |
| `displayObjective(String)` | `String` | `null` | 展示正文；null、空白或与正文相同时不区分（见注意事项） |
| `runNow(boolean)` | `boolean` | `true` | true = 首轮立即到期，由节拍派发；false = 登记后等一个间隔（5 秒） |
| `locale(Locale)` | `Locale` | `null` | 目标的语言：用于每轮提示词、程序轮输入和完成证据复核的拒绝说明；null = 跟随引擎语言。`/goal` 命令取命令上下文的语言 |

### 7.3 GoalPatch（修改补丁）

入口 `GoalPatch.create()`，null = 保持原值。

| 方法 | 类型 | null 语义 | 其它 |
|---|---|---|---|
| `objective(String)` | `String` | 保持 | 空白也视为未设置；会 `trim` |
| `maxTokens(Long)` | `Long` | 保持 | 0 = 不限制，负数按 0 |
| `maxDurationMs(Long)` | `Long` | 保持 | 0 = 不限制，负数按 0 |
| `maxIterations(Integer)` | `Integer` | 保持 | 0 = 不限制，负数按 0 |
| `locale(Locale)` | `Locale` | 保持 | 可替换目标的语言，后续提示词、程序轮输入和完成证据复核的拒绝说明使用新语言；不调用或传 null 都表示保持，不能用补丁清空语言 |

### 7.4 GoalStatus

| 值 | 含义 | `isActive` | `isTerminal` | `isResumable` |
|---|---|---|---|---|
| `PURSUING` | 进行中，会被调度推进 | 是 | 否 | 否 |
| `PAUSED` | 已暂停 | 否 | 否 | 是 |
| `BLOCKED` | 模型声明阻塞或错误熔断 | 否 | 否 | 是 |
| `ACHIEVED` | 已达成 | 否 | 是 | 否 |
| `BUDGET_LIMITED` | Token 或时长预算耗尽 | 否 | 是 | 否 |
| `ITERATION_LIMITED` | 轮次预算耗尽 | 否 | 是 | 否 |

单槽判定：已有**非终态** goal 时 `create` 返回 `CONFLICT`（detail 为「当前会话已有进行中的 Goal，请先清除后再创建」）；已是终态时可直接覆盖创建。

### 7.5 GoalSnapshot.toMap 字段

| 键 | 值 | 说明 |
|---|---|---|
| `id` | String | goal 标识（仅用于列表行区分，门面按 sessionId 定位） |
| `type` | `"GOAL"` | 与 loop 行区分 |
| `prompt` | String | 目标正文 |
| `running` | boolean | 快照时刻是否在跑 |
| `currentIteration` | int | 已完成轮次 |
| `maxTokens` | long | 仅 > 0 时出现 |
| `maxDurationMs` | long | 仅 > 0 时出现 |
| `lastResult` | String | 仅非 null 时出现 |
| `lastExecutedAt` | String | ISO-8601，仅 > 0 时出现 |
| `goal.condition` | String | 目标正文 |
| `goal.status` | String | 状态枚举名 |
| `goal.iteration` | int | 已完成轮次 |
| `goal.maxIterations` | int | 轮次预算 |
| `goal.consumedTokens` | long | 已消耗 Token |
| `goal.maxTokens` | long | Token 预算 |
| `goal.startedAt` | String | ISO-8601，仅 > 0 时出现 |

### 7.6 程序轮结果如何结算

| 引擎结算结果 | goal 的处理 |
|---|---|
| `COMPLETED` / `MAX_TURNS`，有非空白最终回答 | 普通轮次记账：轮次 +1、累计实际 Token、检查停滞并复核完成证据；不等于目标已达成 |
| `COMPLETED` / `MAX_TURNS`，无非空白最终回答 | 跳过，不记账 |
| `FAILED`，轮次已开始 | 按异常分级处理（1.5） |
| `FAILED`，轮次未开始；或其余结局，如忙时丢弃、取消、审批挂起 | 跳过，不增加轮次、Token 或错误计数 |

`GoalOutcome` 类型仍为 `public`，但 `RoundResult` 到 `GoalOutcome` 的转换是包内实现，宿主没有传入该类型以结算 goal 轮次的入口。宿主用 `HostSink` 呈现轮次，用 `GoalSnapshot` 或监听器看目标状态，不构造或返回 goal 轮次结论。

### 7.7 /goal 命令

语法、flag 与回执见 5.1，命令边界见 5.2。

### 7.8 模型工具（GoalTalent）

仅挂到顶层请求（子代理委派不挂），且仅当会话存在**非终态** goal 时对模型可见（`isSupported`）。

| 工具 | 参数 | 作用 |
|---|---|---|
| `goal_get` | 无 | 返回 `{goal:{taskId, objective, status(小写), iteration, maxIterations?, remainingIterations?, elapsedSeconds, consumedTokens, maxTokens?, budgetExceeded, maxDurationMs?, remainingDurationSeconds?}, remaining_tokens, completionBudgetReport}`；无 goal 返回 `NO_GOAL` |
| `goal_update` | `status`：`complete` 或 `blocked` | `complete` 过闸后标记 `ACHIEVED`，返回含预算摘要的 `completionBudgetReport`；`blocked` 转 `BLOCKED` |

### 7.9 完成判定与工具错误码

错误统一返回 `{"error":true,"code":"...","message":"..."}`。

| 错误码 | 触发条件 |
|---|---|
| `INVALID_PARAMETER` | `status` 为空或不是 `complete` / `blocked` |
| `NO_SESSION` | 无会话 ID |
| `NO_GOAL` | 当前会话无 goal |
| `GOAL_NOT_ACTIVE` | goal 不在 `PURSUING` |
| `ACTION_EVIDENCE_REQUIRED` | 执行型目标且已记录的证据为 false |
| `TODO_UNFINISHED` | TODO 清单有 `- [ ]` / `- [/]` 项 |
| `VALIDATION_FAILED` | 验证器未通过（message 含验证器 detail） |

### 7.10 内置验证器

| 验证器 | 匹配关键词（目标小写包含） | 行为 |
|---|---|---|
| `TestsPassValidator` | `test` `pass` `check` `ensure` `verify` | 按会话工作目录下的文件选择命令：`pom.xml` → `mvn test`；`build.gradle(.kts)` → `gradle test`；`package.json` → `npm test`；`setup.py` / `pyproject.toml` → `python3 -m pytest`。未识别项目类型时不通过 |
| `BuildPassValidator` | `build` `compile` `implement` `refactor` `fix` `create` `add` `write` | `pom.xml` → `mvn compile -q -o`；`build.gradle(.kts)` → `gradle compileJava -q`。无匹配构建文件时通过 |
| `NoopValidator` | 无命中时使用 | 恒通过，打 warn |

命令正常退出时，退出码 0 通过，非 0 不通过（detail 附输出末尾最多 500 字符）。无工作目录、命令执行异常或超时等属于「无法判定」，由 `ValidatorPolicy` 决定是否放行。

### 7.11 状态键

| 常量 | 键名 | 类型 | 说明 |
|---|---|---|---|
| `GoalExtension.STATUS_GOAL` | `goal.status` | `SessionStatus.Key<GoalStatus>` | 当前 goal 状态，无 goal 为 null；事实口径，不受开关影响 |

---

## 八、存储

存储介质是会话实现的细节（文件 / 内存 / Redis / JDBC），goal 只依赖 `AgentSession` 接口。

| 位置 | 键（`GoalAttrs`） | 内容 | 是否落盘 |
|---|---|---|---|
| `session.getContext().data()` | `session.goal`（`GoalAttrs.GOAL`） | Map 投影，单槽一条 | 是，每次变更后 `updateSnapshot()` |
| `session.attrs()` | `session.goal.state`（`GoalAttrs.GOAL_STATE`） | 包内运行态，首次访问从投影 hydrate | 否 |
| `session.attrs()` | `session.goal.running`（`GoalAttrs.GOAL_RUNNING`） | 轮次防重入标记（可观测镜像） | 否 |
| `session.attrs()` | `session.goal.round.guard`（`GoalAttrs.GOAL_ROUND_GUARD`） | 轮次守护对象（显式锁 + 停等 Condition） | 否 |

投影字段（由 `GoalProjection` 唯一定义）：`goalId`、`objective` 与 `condition`（双写，读取时 `condition` 优先）、`status`、`consumedTokens`、`maxTokens`、`maxIterations`、`startEpochMs`、`maxDurationMs`、`currentIteration`、`lastResult`、`lastExecutedAt`、`stagnationCount`、`consecutiveErrors`（后四项仅非零/非空时写入）、`locale`（目标的语言，语言标签如 `en`、`zh-CN`；仅指定了语言时写入，缺失即跟随引擎）。上一轮指纹、错误类型/摘要、连续同类错误数与工具证据不持久化，重启后从零计。

`GoalAttrs` 包内可见，宿主不应直接读写这些键：投影走 `GoalProjection`，运行态走 `GoalExtension` 门面，状态事实走 `engine.status(session).get(GoalExtension.STATUS_GOAL)`。`GoalAttrs.GOAL` 的值不可改，改值会丢失存量 goal。

`GoalProjection` 速查：

| 方法 | 说明 |
|---|---|
| `from(FlowContext)` / `from(Object)` | 读取投影；无效时返回 null，不抛异常 |
| `statusOf(FlowContext)` | 只读状态枚举 |
| `builder()` … `build()` | 逐字段构造（`statusName` 容忍非法名） |
| `writeTo(FlowContext)` | 覆盖写入上下文，不落盘 |
| `toMap()` | 转为投影 Map |
| `getXxx()` / `isActive()` / `isTerminal()` | 类型化读取 |

---

## 九、API 速查

| 方法 | 返回 | 时态 | 说明 |
|---|---|---|---|
| `GoalExtension.builder()` | `Builder` | 装配 | 唯一构造入口 |
| `addListener(listener)` | `GoalExtension` | 装配 | 挂接后调用 |
| `registerValidator(matcher, validator)` | `GoalExtension` | 装配 | 挂接后调用；AND 语义 |
| `create(sessionId, spec)` | `HarnessResult<GoalSnapshot>` | 管理（`/goal <目标>` 同路径） | 建并挂调度；会话不存在 `NOT_FOUND`；单槽冲突 `CONFLICT`；规格非法 `INVALID` |
| `get(sessionId)` | `GoalSnapshot` | 管理 | 当前 goal，无则 null（不新建会话） |
| `update(sessionId, patch, stopper)` | `HarnessResult<GoalSnapshot>` | 管理 | `NOT_FOUND`；终态或停稳超时 `CONFLICT`；补丁非法 `INVALID` |
| `pause(sessionId)` | `HarnessResult<Void>` | 管理（`/goal pause` 同路径） | 仅 `PURSUING`，否则 `CONFLICT` |
| `resume(sessionId)` | `HarnessResult<Void>` | 管理（`/goal resume` 同路径） | `PAUSED` / `BLOCKED`，否则 `CONFLICT` |
| `trigger(sessionId)` | `HarnessResult<Void>` | 管理 | 仅活跃态；扩展停用 `DISABLED` |
| `remove(sessionId)` | `HarnessResult<Void>` | 管理（`/goal clear` 同路径） | 先摘调度再清除；无 goal `NOT_FOUND` |
| `recover()` / `recover(sessionFilter)` | `int` | 运维 | 按 `goal/active/` 索引恢复（可按会话过滤），只挂调度不立即跑；索引读失败抛 `IOException`（要让宿主退避重试，不能当成「没有活跃 goal」） |
| `recover(sessionIds, statusReader)` | `int` | 运维 | 枚举会话，返回读到活跃状态并尝试登记的条目数 |
| `hasActiveGoals()` | `boolean` | 运维 | 是否仍有 goal 在调度（闲置回收判定） |
| `hasScheduler()` | `boolean` | 运维 | 是否装配了调度器 |
| `setEnabled(Boolean)` | — | 运维 | 同时开关工具、命令；关闭时停全部调度（建议经 `engine.setExtensionEnabled`） |
| `GoalExtension.STATUS_GOAL` | `SessionStatus.Key` | — | 状态事实键 |
| `GoalTalent.isGoalTool(name)` | `boolean` | — | 是否 `goal_` 前缀工具 |

扩展钩子：`onAttach` 装配运行态、调度、命令与工具；`onRequestAssemble` 为顶层请求挂 `GoalTalent`；`contributeSessionStatus` 贡献 `STATUS_GOAL`；`onSessionInterrupt` 在用户停止会话时暂停 goal；`onSessionRemove` 注销该会话的调度登记；`onDetach` 关闭调度器（会话里的 goal 记录保留）。

---

## 十、注意事项

1. **扩展点的注册时机**：`addListener` / `registerValidator` 须在扩展挂接到引擎后调用；也可用 `GoalExtension.Builder.listener(...)` 预注册监听器。
2. **呈现与结算分开**：程序轮的文本、Token 与工具证据由引擎采集，goal 自行结算。宿主无需提供统计值；完成证据以本轮成功的非内部工具调用为准（1.4）。
3. **错过的 goal 轮不补发**：忙、待审批、有用户积压或后台子任务未结束时跳过，仍登记的活跃目标到下一次到期再试。
4. **门面只取不建会话**：`create`、`get`、`pause` 等门面经 `engine.getSessionOrNull(sessionId)` 取会话；会话不存在时 `get` 返回 null，写方法在通过归属和适用的开关检查后返回 `NOT_FOUND`。调度也不重建会话（6.8）。
5. **停用期间**：`create` 仍可写入状态但不挂调度；`trigger` 返回 `DISABLED`（通过归属检查后），`recover` 返回 0。重新启用不会自动恢复调度（6.7）。
6. **恢复不清零错误计数**：`resume` 不重置计数，普通轮次成功记账才清零；因错误熔断的 goal 恢复后若立即再失败，可能再次熔断。
7. **预算耗尽的收尾轮**：Token / 时长耗尽时尝试投递一轮收尾总结。收尾轮也可能被跳过；其结果不写入 `lastResult`，也不增加轮次或 Token 计数。收尾异常只记日志，不参与熔断。收尾后若 goal 仍为 `PURSUING`，转 `BUDGET_LIMITED`；轮次预算耗尽没有收尾轮。
8. **时长预算只在轮前检查**：单轮执行时间可能超出 `maxDurationMs`，下一轮开始前才转 `BUDGET_LIMITED`。
9. **displayObjective 的实际效果**：按当前源码，设置了不同的展示正文后，运行态只保存展示正文；后续每轮提示词、执行型关键词判定与验证器匹配均基于展示正文，执行正文（如拼入的附件全文）不会被保存。
10. **默认验证器会执行真实构建命令**：`mvn test` 等命令在本轮会话工作目录同步执行，可能耗时较长；不需要时用 `validatorEnabled(false)`，或注册更精确的自定义验证器（注意内置验证器按 AND 与自定义验证器一起生效）。
11. **装配用构建期 `extensionAdd`**：同一实例重复 `extensionAdd` / `addExtension` 只算一次（按引用查重）；运行期 `addExtensionIfAbsent` 按类型查重并返回已有实例，仅 `runtimeMutable` 时可用；**SERVER 模式（`runtimeMutable=false`）下 build 之后不能再挂扩展**（抛 `IllegalStateException`）。`/goal` 命令注册幂等，引擎上已有同名命令时保持原实例。
12. **没有「只关命令」的开关**：`onAttach` 会注册 `/goal`。`engine.setExtensionEnabled(goal, false)` 同时停用命令、工具与调度（受 `runtimeMutable` 约束）；初始停用可在挂接前调用 `goal.setEnabled(false)`。
13. **`jobManager(null)` 之后不会自动推进**：`hasScheduler()` 为 false，`trigger` 仍可手动跑一轮。
14. **`GoalSpec` 的负数会被夹到 0**：`maxTokens(-1)` 表示「不限制」而不是报错；命令行 `--max-tokens -1` 同理。需要拒绝非法参数时在调用前自行校验。
15. **重启恢复用 `recover`，不要用 `resume`**：`recover()` / `recover(sessionFilter)` / `recover(sessionIds, statusReader)` 只挂调度，不让首轮立即到期；`resume` 用于恢复 `PAUSED` / `BLOCKED`。开启 `programRuns` 时由 `HarnessHost` 按会话过滤范围恢复。
16. **`stopper` 只负责「怎么停」**：`update` 的停流时序由门面完成；停不稳返回 `CONFLICT`（goal 保持暂停，可重试）。
17. **`BudgetThresholds` 为包内类型**：宿主只能通过 `Builder.budget(...)` 配置阈值。
18. **goal 轮不解析 `@子代理`**：每轮提示词由框架拼装（目标原文不在开头），程序输入关闭命令与提及识别，各入口一致；目标里写的 `@名字` 只是普通文本。想让某个子代理参与，在目标里写明让模型委派给它。宿主按来源识别 goal 轮时用 `GoalExtension.SOURCE_GOAL`，不要写裸字符串。
