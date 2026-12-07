# solon-ai-harness-loop

solon-ai harness 引擎插件：**会话定时任务**（`/loop` 命令、`loop_*` 模型工具、宿主 API）。

每个会话可以建多条任务，按**固定间隔**、**cron** 或**一次性时刻**触发；到点时尝试用任务提示词运行一轮，会话不存在或忙时跳过。任务可持久化到任意 `MountSource`（本地目录、db、http 等）。

- 包名：`org.noear.solon.ai.harness.extension.loop`
- 起始版本：4.2.0（独立模块）
- 宿主只需接触一个类：`LoopExtension`（门面 + Builder）

**两种时态**（第 4 章总览，第 5、6 章分别给出自己接线时的完整示例；用 L0 宿主骨架时见第 3 章）：

| 时态 | 用户在哪里操作 | 宿主入口：L0（`HarnessHost`） | 宿主入口：自己接线（L1） | 本插件的入口 |
|---|---|---|---|---|
| 使用态 | 对话框 / IM 里输入 `/loop --every 30m 检查 CI`，或对模型说"每天 9 点提醒我" | `host.submit` / `host.stream`（骨架内部调 `engine.handle`） | `engine.handle`（唯一执行入口，第 0 步受理判定） | `/loop` 命令；模型调用 `loop_add` 等工具 |
| 管理态 | 定时任务面板里点「新建 / 编辑 / 启停 / 立即执行 / 删除」 | 宿主管理接口里先鉴权，再 `host.admin(tenant).call(sid, LoopExtension.class, 操作)` | 宿主管理接口里直接调门面 | `LoopExtension` 门面方法 |

任务到点后的那一轮（后台态）：Loop 把 `ProgramRound` 投递到 `HarnessEngine` 的程序收件箱（`ProgramInbox`）。L0 下由 `HarnessHost` 的统一派发器接管，走 `HostSink` 回调链（第 3 章）；L1 可接同一个引擎级派发接口，无宿主认领时由引擎无头运行（4.4、5.4）。

---

## 1. 功能介绍

### 1.1 与 goal 插件的区别

本模块与会话目标（`solon-ai-harness-goal`）各自维护任务和调度状态，共用引擎的程序收件箱：

| 维度 | loop（本模块） | goal |
|---|---|---|
| 数量 | 每会话可多条 | 每会话一个 |
| 驱动方式 | 按时间表独立触发（间隔 / cron / 一次性） | 由目标状态驱动续轮 |
| 记录内容 | 只记最终文本（`lastResult`）与轮次 | 有预算与完成判定 |

Loop 每轮把任务语言写进程序输入；解析顺序为「任务语言 > 引擎语言 > 全局默认语言」。已有任务可用 `LoopPatch.locale` 换语言（不调 = 保持）。

### 1.2 调度与执行流程

```text
到点（IJobManager 回调）/ 手动 trigger / 失败重试
  → 检查会话归属、扩展是否已摘除、任务是否仍为当前版本且启用
  → getSessionOrNull：会话不存在则跳过，不新建
  → isIdle 为 false 或有运行中的子任务：跳过
  → 同一任务的运行标记（CAS）：上一轮未结算则跳过
  → engine.submitProgram(session, ProgramRound)，来源 loop，忙时 DROP，无人认领 RUN_HEADLESS
  → 等待 RoundResult 结算，更新任务记录，释放运行标记
```

- **节拍与合并**：`IJobManager` 仍负责 cron / 固定延迟（`fixedDelay`）节拍。调度回调等待本轮结算；到点、手动触发和重试共用同一任务的运行标记。重叠触发直接跳过，不会补跑，也不用收件箱的排队合并键。收件箱投递时在会话锁内再次检查忙态；若受理时又变忙，也不入队。
- **错误计数是任务级、瞬态的**：只有已开跑并结算为 `FAILED` 的程序轮（或调度器执行路径捕获的异常）才计失败；跳过不增不清，成功清零。阈值经 `maxErrors` 的 `IntSupplier` 每次读取，最小为 1。第 n 次失败后延迟 `5 × n` 秒走同一触发路径重试，不改变 job 节拍；达到阈值时停用并注销 job。结局映射见 7.5。
- **一次性任务**：只有 job 到点触发并通过前置守卫、拿到运行标记才会在结算后删除，不论成功、跳过还是失败（包括投递后因忙而 `DROP`）。投递前因为缺会话、忙或任务已在跑而跳过，不删除；手动 `trigger` 和退避重试不主动消耗一次性配额。到点轮失败后被删除的任务也不会再跑已安排的重试。保留记录不代表 cron 还有下一次触发时刻。
- **版本与身份**：`update` 会用同 id 的新版本替换旧版本，共享运行锁与错误计数。派发与受理会核验任务版本；已在途的轮次结算时，结果记到当前版本上。一次性清理只按对象身份删除触发这轮的版本，不误删新版本。
- **job 名**：`loop-<实例序号>:<sessionId>:<taskId>`。`JobManager` 是 JVM 单例，同名 job 已存在时会静默沿用旧 job（新回调被丢弃），所以插件按实例生成进程内唯一前缀；宿主无需传标识，job 名不落盘。
- **多节点**：触发时先查会话归属；非持有节点不加载会话、不投递程序轮。

### 1.3 引擎钩子

| 钩子 | 行为 |
|---|---|
| `onAttach` | 绑定引擎；`store(dir)` 形式此时取引擎状态来源；注册 `/loop` 命令（总是注册，幂等）；加载并调度存储中的任务 |
| `onRequestAssemble` | 仅顶层请求挂 `LoopTalent`（委派请求不挂：子代理走临时会话，建出的任务会成为孤儿） |
| `contributeSessionStatus` | 贡献 `STATUS_TASKS`（只读内存计数） |
| `onSessionRemove` | 停止并删除该会话全部任务（幂等；非持有节点不动别人的任务） |
| `isQuiescent` | 无启用任务时为 true（`hasActiveTasks()` 为 false）：只剩暂停任务的引擎可被引擎池闲置回收，记录保留，下次挂接时恢复 |
| `onDetach` | 卸载全部 job，保留存储记录；此后不再写盘、不再注册 job、不再放行触发，直到下次加载 |

不实现 `onSessionInterrupt`：用户中断不会删除或暂停定时任务。

---

## 2. 依赖

```xml
<dependency>
    <groupId>org.noear</groupId>
    <artifactId>solon-ai-harness-loop</artifactId>
    <version>${solon-ai.version}</version>
</dependency>
```

本模块依赖 `solon-ai-harness-core`、`solon-scheduling-simple`、`java-cron`（cron 预校验，与 `solon-scheduling-simple` 内部同一解析器）。聚合包 `solon-ai-harness` 已包含本模块。**引入不等于装配**：插件上了类路径不会自己生效，要在构建引擎时用 `HarnessEngine.Builder.extensionAdd(...)` 挂上（写法见 3.2 与 4.1；引擎构建见 [harness-core README 一 上手](../solon-ai-harness-core/README.md) 的 1.2、1.4）。

缺省调度依赖 `JobManager.getInstance()`（需 `solon-scheduling-simple` 已启动）。未显式 `jobManager(null)` 却取不到 JobManager 时，构建会打 WARN。没有 JobManager 时不会自动到点触发，但仍可手动 `trigger`，并经过相同守卫。

---

## 3. 用 L0 时（HarnessHost）

用宿主骨架 `solon-ai-harness-host`（L0）时，由骨架接管到点轮次的执行、输出回调和结束后的积压续发：应用不必登记派发器、不直接调 `engine.handle`、不手写 `drain`。骨架整体见 [host README](../solon-ai-harness-host/README.md)；多租户上线见 [QUICKSTART-SAAS.md](../solon-ai-harness-host/docs/QUICKSTART-SAAS.md)。

第 4~6 章里的命令语法、命令边界、门面语义与结果码在 L0 下同样适用；4.4、5.4 的手动接线只适用于 L1。

### 3.1 骨架代办了什么

| 方面 | 骨架的做法 |
|---|---|
| 登记派发器 | 每个 `HarnessHost` 首次取到某个引擎时（`host.warmup` 或首次使用该租户），在该引擎登记一个标识为 `host` 的 `ProgramDispatcher`，不是为 Loop 单独登记。`programRuns(...)` 缺省接管全部会话；`programRuns(sid -> ...)` 只认领命中的会话；`programRuns(false)` 不登记。没有派发器认领的 Loop 轮次由引擎无头执行 |
| 跑一轮 | Loop 先查询已有会话，成功投递后，派发器把收件箱交来的原 `HarnessInput` 异步交给 `host.submit`，走统一受理与开流路径。忙时不把 Loop 轮次加进积压 |
| 回调 | 与用户轮次共用 `HostSink` / `RunSink` 链（打开、准备、事件、终态）；`run.isProgram()` 为 true，`run.getProgramChannel()` 为 `LoopExtension.SOURCE_LOOP`（值为 `"loop"`，按常量比较），`run.getInput().getOrigin()` 为 `channel(LoopExtension.SOURCE_LOOP)`。派发器标识 `host` 不会替换程序来源 `loop` |
| 结论 | Host 用 `RunOutcome` 展示宿主终态；Loop 调度线程等待引擎收件箱的 `RoundResult`，不依赖宿主翻译结果（见 7.5） |
| 停止 | `host.interrupt` / `admin.interrupt` 同样能停掉到点的一轮（被停的一轮按 skip 计，不计错误） |
| 续发 | 本轮结束后自动续发积压（本轮占用期间用户发来的消息、延后的 `/loop` 命令） |
| 管理态 | `host.admin(tenant).call(sid, LoopExtension.class, 操作)` 按固定顺序检查：`sessionId` 为空 → `INVALID`；扩展未装配 → `DISABLED`；会话不归本节点 → `NOT_OWNER`；会话不存在 → `NOT_FOUND`（只查不建）；再执行操作。成功后自动续发积压 |
| 删除会话 | `host.closeSession(tenant, sid, ...)`：判忙 → 通知扩展（本插件由 `onSessionRemove` 删掉该会话全部任务）→ 删存储 |

### 3.2 宿主还要做什么

1. **构建期挂上插件**，并让 Host 取到该引擎（需要重启后主动接管时用 `host.warmup(...)`）。派发器绑定前已触发的 Loop 轮次可能走无头路径：

```java
HarnessEngine engine = HarnessEngine.of(ws, ".solon/")
        .stateSource(stateSrc)
        /* ... */
        .extensionAdd(QueueExtension.builder().maxSize(20).build())                    // 建议同装：到点那一轮期间的用户输入进积压
        .extensionAdd(LoopExtension.builder().store("loop").quota(sid -> 20).build()) // 挂接时取引擎状态来源
        .build();
```

2. **不要给同一批会话重复登记派发器**。引擎按注册顺序选第一个会话谓词命中者。一个引擎接多个宿主时，用 `programRuns(sid -> ...)` 划分接管范围，避免较早登记的派发器抢先认领。

3. **在 `HostSink.runFinished` 里按 `run.isProgram()` 发通知**。到点的一轮没人在线等，常见做法是给会话主人发站内信 / 邮件 / IM。回复目标从会话 ID 推出来，不要从 `run.getInput().getOrigin()` 取（来源是 `channel("loop")`，没有聊天 ID）：

```java
final class ProgramAwareSink implements HostSink {
    @Override
    public void runFinished(HostRun run, RunOutcome o) {
        if (run.isProgram() && LoopExtension.SOURCE_LOOP.equals(run.getProgramChannel())
                && o.isCompleted() && !o.isAbnormal()
                && o.getResultText() != null && !o.getResultText().trim().isEmpty()) {
            notices.add(run.getSessionId(), "[定时任务] " + o.getResultText());   // 按会话 ID 找到接收人
        }
    }
}
```

4. **使用态不用写 loop 专属代码**。用户在对话里输入 `/loop` 只是一条普通提交，回执在 `SubmitResult.getReplyText()`（推送型宿主在 `HostSink#reply`）；模型调用 `loop_*` 工具建的任务也一样由骨架到点代跑：

```java
@Post
@Mapping("/chat/{tenant}/{sid}")
public Result<String> chat(String tenant, String sid, String text, Context ctx) {
    // text 例如："/loop --every 30m 检查线上告警"、"/loop list"、"每天 9 点提醒我看日报"（模型用 loop_* 工具建任务）
    SubmitResult r = host.submit(tenant, sid, HarnessInput.of(text)
            .origin(InputOrigin.of("web", userOf(ctx), sid, null)));
    switch (r.getDisposition()) {
        case REPLY:    return Result.succeed(r.getReplyText());                       // /loop 的回执
        case STARTED:  return Result.succeed(r.getRun().await(Duration.ofMinutes(5)).getResultText());
        case DEFERRED: return Result.succeed("排队中（第 " + r.getBacklogPosition() + " 位）");  // 忙时 /loop 进积压
        default:
            ctx.status(r.httpStatus());
            return Result.failure(r.httpStatus(), r.getRejectDetail());
    }
}
```

5. **管理接口先鉴权，再 `host.admin`**。鉴权不在框架里（它拿不到角色、租户成员关系等上下文），门面本身也不校验作用域（6.7）。写法与 [host README §5.1](../solon-ai-harness-host/README.md#51-完整示例管理接口) 一致（`reply` 把 `HarnessResult` 转成应答，见该节）：

```java
@Controller
@Mapping("/admin/{tenant}/{sid}")
public class LoopAdminController {
    @Inject
    HarnessHost host;
    @Inject
    Authz authz;                                                // 你的鉴权

    private SessionAdmin admin(String action, String tenant, String sid, Context ctx) {
        authz.require(action, tenant, userOf(ctx), sid);        // 先鉴权，再进管理态
        return host.admin(tenant);
    }

    @Get
    @Mapping("loop")
    public Result<List<LoopTask>> loopList(String tenant, String sid, Context ctx) {
        return reply(admin("loop.read", tenant, sid, ctx)
                .call(sid, LoopExtension.class, (loop, s) -> HarnessResult.ok(loop.list(sid))), ctx);
    }

    @Post
    @Mapping("loop/add")
    public Result<LoopTask> loopAdd(String tenant, String sid, String prompt, Integer intervalMinutes, String cron, Context ctx) {
        return reply(admin("loop.write", tenant, sid, ctx)
                .call(sid, LoopExtension.class, (loop, s) ->
                        loop.schedule(sid, LoopSpec.of(prompt).everyMinutes(intervalMinutes).cron(cron))), ctx);
    }

    @Post
    @Mapping("loop/trigger")
    public Result<Void> loopTrigger(String tenant, String sid, String taskId, Context ctx) {
        return reply(admin("loop.write", tenant, sid, ctx)
                .call(sid, LoopExtension.class, (loop, s) -> loop.trigger(sid, taskId)), ctx);
    }

    // loop/pause、loop/resume、loop/remove 同理：loop.pause / resume / remove(sid, taskId)
}
```

会话是否存在由 `admin.call` 检查（6.7 第 1 条的「先校验会话」在 L0 下不用自己写），宿主自己的用户归属仍在鉴权里做。要「停止并删除」正在跑的一轮时，先 `admin.interrupt(sid, InterruptMode.CANCEL_STREAM)`（只停当前轮、保留排队），再 `call(... loop.remove(sid, taskId))`。

---

## 4. 自己接线（L1）：装配与两种时态

本章及第 5、6 章面向不用 `HarnessHost`、直接调 `engine.handle` 自己编排的宿主。`handle` + `InputOutcome` 的用法见 [ENGINE-L1 一 核心 API](../solon-ai-harness-core/docs/ENGINE-L1.md)，两段式宿主骨架见 ENGINE-L1 二（2.1 最小骨架、2.2 完整宿主），会话插件的接线见 ENGINE-L1 三。

### 4.1 最小装配

推荐在构建期装配（STANDALONE / SERVER 通用）：

```java
import org.noear.solon.ai.harness.extension.loop.LoopExtension;

// store("loop")：挂接时取引擎的状态来源，任务按会话分存到 loop/<encode(sid)>.json。
// 不登记宿主派发器也能运行：由引擎无头执行，不推送到用户渠道。
LoopExtension loop = LoopExtension.builder().store("loop").quota(sid -> 20).build();
HarnessEngine engine = HarnessEngine.of(ws, ".solon/")
        .stateSource(stateSrc)
        /* ... */
        .extensionAdd(loop)
        .build();

```

运行期装配只作为另一种写法：`engine.addExtensionIfAbsent(...)` **仅 `runtimeMutable` 时可用（STANDALONE 缺省），SERVER 模式 build 之后调用抛 `IllegalStateException`**：

```java
LoopExtension loop = engine.addExtensionIfAbsent(LoopExtension.builder()
        .store(engine.getStateSource(), "loop")
        .build());
```

装配要点：

- `store("loop")` 在挂接时才取 `engine.getStateSource()`，所以构建期不必先拿到引擎；挂接时引擎没有状态来源则只在内存。它不带旧单文件迁移参数，需要迁移时用 `store(stateSrc, "loop", "tasks.json")`（4.2）。
- `addExtensionIfAbsent` 按类型幂等：引擎上已有 `LoopExtension` 时返回已挂载的那个实例，入参及其配置不生效。同一实例重复 `extensionAdd` / `addExtension` 只算一次（按引用查重，不会二次 `onAttach`）；同类的另一个实例经 `addExtension` 照常挂载。
- `LoopExecutor`、`LoopExtension.addExecutor(...)` 和 `Builder.defaultExecutor(...)` 已移除，不保留兼容接线。需要宿主输出时，使用引擎级派发器（4.4）。
- 装配与插件协作契约见 [ENGINE-L1 三](../solon-ai-harness-core/docs/ENGINE-L1.md)（3.1 插件协作契约、3.2 装配）。

装配完成后两种时态都已可用：用户输入 `/loop ...` 或让模型调用 `loop_add`（使用态），宿主也可以直接调用 `loop.schedule(...)`（管理态）。

### 4.2 Builder 全配置

```java
import org.noear.solon.scheduling.simple.JobManager;

LoopExtension loop = LoopExtension.builder()
        .store(stateSrc, "loop", "tasks.json")                   // 来源 + 目录 + 可选的旧单文件（首次加载拆分迁移）；不设 = 只在内存
        .sessionAlive(id -> Files.isDirectory(sessionsRoot.resolve(id))) // 加载时孤儿清理
        .maxErrors(() -> settings.getLoopMaxErrors())            // 连续失败阈值，每次实时读
        .maxTasks(500)                                           // 本实例任务总量上限（跨全部会话）
        .quota(sid -> 20)                                        // 按会话（租户）配额；≤0 = 不限，缺省不限
        .triggerWrapper(r -> () -> withLogScope(r))              // 包装调度线程（如日志归属）
        .jobManager(JobManager.getInstance())                    // 自备调度器；传 null 关闭调度
        .build();

HarnessEngine engine = HarnessEngine.of(ws, ".solon/").stateSource(stateSrc) /* ... */ .extensionAdd(loop).build();
```

`store` 的三个重载互相覆盖，以最后一次调用为准。`store(source, dir[, legacyFile])` 接收任意 `MountSource`。测试或演示可用内存来源，并关闭自动调度：

```java
import org.noear.solon.ai.mount.source.InMemoryMountSource;

LoopExtension loop = LoopExtension.builder()
        .store(new InMemoryMountSource(), "loop")
        .jobManager(null)            // 不注册 job，不依赖 Solon 容器；不禁用手动 trigger
        .build();
```

远端（db、http 等）存储：自行实现 `MountSource`（包 `org.noear.solon.ai.mount.source`）并传入 `store(...)` 即可。本插件对来源的使用包括 `normalize`、`isDirectory`、`list`、`exists`、`readStringOrNull`、`writeString`（整体写入）、`deleteIfExists`，以及损坏备份与旧文件迁移时的 `move`；写入原子性取决于该来源的 `capabilities().isAtomicWrite()`。

### 4.3 两种时态

```mermaid
flowchart LR
    subgraph 使用态
        U1["对话框 / IM 输入"] --> H["engine.handle<br/>受理判定 + 分派"]
        H --> C["/loop 命令"]
        H --> T["模型调用 loop_add 等工具"]
    end
    subgraph 管理态
        U2["定时任务面板"] --> API["宿主管理接口"]
    end
    C --> L[("LoopExtension<br/>任务表 loop/&lt;sid&gt;.json")]
    T --> L
    API --> L
    L --> J["Loop 调度器（到点）"] --> P["ProgramRound → engine.submitProgram"]
    P --> I["ProgramInbox（忙则 DROP）"]
    I --> D["宿主派发或引擎无头运行"] --> R["engine.handle（程序输入）"]
```

| 对比项 | 使用态 | 管理态 |
|---|---|---|
| 用户动作 | 在对话中输入 `/loop --every 30m 检查 CI`；或用自然语言让模型建任务 | 在任务面板里新建、编辑、启停、立即执行、删除 |
| 宿主入口 | 统一输入入口：`engine.handle(HarnessInput)` | 宿主自己的管理接口，直接调门面 |
| 是否经过 `handle` 受理判定 | 是：任务运行中输入的 `/loop ...` 由引擎入积压，返回 `DEFERRED`；模型工具在任务内执行 | 否：随时可调 |
| 本插件入口 | `LoopCommand`（引擎内分派）、`LoopTalent`（`loop_add` / `loop_list` / `loop_control`） | `schedule` / `update` / `pause` / `resume` / `trigger` / `remove` / `removeAll` / `get` / `list` |
| 结果怎么返回 | 命令：回执文本 `outcome.getCommandOutput()`；工具：JSON 交给模型 | 写操作返回 `HarnessResult`（按 `getCode()` 判定，不抛业务异常）；读操作返回 `LoopTask` 快照 |
| 特有操作 | 自然语言创建任务（模型调用 `loop_add`，包括一次性任务） | 修改任务（`update`）、宿主扩展字段（`extra`）、跨会话列表（`listAll`） |

两种时态操作的是**同一张任务表**：对话里 `/loop` 或 `loop_add` 建的任务会出现在面板里；面板上暂停后，对话里 `/loop list` 看到的也是 `paused`。到点统一向引擎收件箱投递，输出去向取决于宿主是否认领，与任务从哪里创建无关。

### 4.4 到点轮次：引擎派发与输出

Loop 自己构造带语言的程序输入，在 `ProgramRound` 中指定 `DROP` 和 `RUN_HEADLESS`。不接宿主时，收件箱调用 `engine.handle` 并运行已受理的请求；Loop 更新任务记录，但不会向用户渠道推送，也不会替宿主续发用户积压。

需要推送时，在引擎构建后用 `engine.addProgramDispatcher(channel, claim, dispatcher)` 接入已有的宿主执行链（5.4），或直接用 L0（第 3 章）。`claim` 按会话 ID 匹配，传 null 表示全部；谓词抛异常视为不匹配。首个命中的派发器处理该会话的程序输入，不按 `loop` 等来源分别登记。派发回调只提交工作，不等待轮次结束，也不返回任务结论。宿主应把收到的输入原样交给 `engine.handle`，保留收件箱的票据和语言；拿到 `TASK` 后执行请求，不执行则 `discard()`。不要另建输入或另投 `ProgramRound`。

---

## 5. 自己接线（L1）：使用态，用户在对话中输入

5.1、5.2 的命令语法与边界在 L0 下同样适用（骨架内部同样走 `engine.handle`）；5.3、5.4 的接线在 L0 下由骨架代办（第 3 章）。

### 5.1 用户能输入什么

```text
/loop --every 30m --now 检查 CI 是否通过     # 每 30 分钟，并立即跑首轮
/loop --cron "0 0 9 * * ?" 汇总昨日告警      # 每天 9 点
/loop 提醒我喝水                             # 不带 --every / --cron 时按缺省 5 分钟
/loop list                                   # 列出本会话任务
/loop pause <id>  /  /loop resume <id>
/loop remove <id> /  /loop clear
/loop -- list the files                      # "--" 之后一律当作提示词
```

| 用法 | 说明 |
|---|---|
| `/loop` 或 `/loop list` | 列出本会话任务（状态 paused / running / idle、调度、迭代、最近结果） |
| `/loop --every <interval> <prompt>` | 固定间隔任务；interval 如 `30s`、`5m`、`2h` |
| `/loop <prompt>` | 不带调度参数时按缺省 5 分钟 |
| `/loop --cron "<expr>" <prompt>` | cron 任务（引号可为双引号或单引号） |
| `--now` | 创建后立即执行首轮；其它 `--xxx` 提示 Unknown flag |
| `/loop remove <id>` | 删除任务；若该任务正在执行，用程序级取消（`InterruptMode.CANCEL_STREAM`）停掉这一轮 |
| `/loop clear` | 删除本会话全部任务；若有任务正在执行，同样只停这一轮 |
| `/loop pause <id>` / `/loop resume <id>` | 暂停 / 恢复 |
| `/loop -- <prompt>` | 转义：提示词恰好以 `list`、`clear` 等子命令开头时使用 |

**子命令只在参数个数完全匹配时生效**：`list`、`clear` 必须独占整行，`remove` / `pause` / `resume` 后恰好跟一个 id。所以 `/loop list the files every hour` 照常建任务，不会被当成列表命令。

**旧写法继续可用**（帮助里只展示新写法）：`ls` = `list`、`stop <id>` = `remove <id>`、`stop-all` = `clear`、首参 `30m` = `--every 30m`、首参 `cron:"expr"` = `--cron "expr"`。

间隔单位：`s` / `sec` / `seconds`（向上取整为分钟，至少 1 分钟）、`m` / `min` / `minutes`、`h` / `hour` / `hours`；结果收敛到 [1, 1440] 分钟。命令没有 `trigger` 子命令，也不能创建一次性任务。`/loop list` 与创建回执里打印完整任务 ID，`remove` / `pause` / `resume` 需要传完整 ID。

**停止为什么不用 `InterruptMode.INTERRUPT_ALL`**：`interrupt` 是用户级中断，会清空会话的排队消息、并在历史里补写「用户已取消」。定时轮次是程序发起的，删除任务时只应停掉这一轮，所以命令用 `CANCEL_STREAM`：排队消息保留，历史里也不留取消记录。各停止方式的对照见 [ENGINE-L1 3.4 取消语义与运行期开关](../solon-ai-harness-core/docs/ENGINE-L1.md)；命令文本与直接调门面是同一动作的两条路径（前者得到人读回执，后者得到可判定的 `HarnessResult`，不要两条都走），见 ENGINE-L1 3.3。

用户也可以直接用自然语言，例如"明天下午 6 点提醒我提交周报"、"每 10 分钟看一下部署好了没"：模型会调用 `loop_add`（支持 `at` 一次性时刻）、`loop_list`、`loop_control`，参数规则见 7.7。工具只挂在顶层请求上，子代理委派中不可用。

### 5.2 命令的边界

| 项 | 说明 |
|---|---|
| 注册 | `LoopExtension#onAttach` 自动注册，宿主不用注册 |
| 会话 | 命令作用于 `input.getSession().getSessionId()`，即本次输入所在会话 |
| 结局 | 恒为 `Kind.REPLY`：命令只改任务表并回执，不在本次 `handle` 里开流 |
| 渠道 | `terminalOnly() == false`，Web / IM / 桌面可用；不需要 `.terminal(true)` |
| 忙态 | `runnableWhenBusy()` 为缺省 `false`：任务运行中输入 `/loop ...`，`engine.handle` 由引擎入积压并返回 `DEFERRED`（空闲后执行）；没装 queue 时返回 `REJECTED("busy")` |
| 开关 | `loop.setEnabled(false)` 只关模型工具，`/loop` 照常可用；没有「只关命令」的开关（见 10 第 11 条） |
| 回执格式 | 缺省的缓冲式命令上下文会去掉 ANSI 颜色，回执从 `outcome.getCommandOutput()` 取回 |

### 5.3 命令与工具共用的流程

1. 用户输入 → 宿主 `engine.handle`（第 0 步受理判定：忙时可排队输入由引擎入积压并返回 `DEFERRED`）；
2. `/loop ...`：引擎识别命令，`LoopCommand` 直接操作调度器（与门面同一张任务表；会话归属已在 `handle` 受理时校验过），结局 `REPLY`；
3. 普通消息：结局 `TASK`，模型在这一轮里调用 `loop_add` 等工具，工具同样走 `schedule` 等门面；
4. 到点后 Loop 向引擎收件箱投递一轮，宿主认领时由宿主回投渠道；无人认领则无头运行。

### 5.4 L1 宿主接线：复用输入与终态路径

用户输入与收件箱派来的程序输入共用「受理 → 执行 → 回投 → 续发积压」路径。下例使用同步调用简化展示；已有推流宿主可复用自己的开流与终态回调。先在构建期挂插件：

```java
HarnessEngine engine = HarnessEngine.of(ws, ".solon/")
        .stateSource(stateSrc)
        /* ... */
        .extensionAdd(new QueueExtension())
        .extensionAdd(LoopExtension.builder()
                .store("loop")                                     // 任务随引擎状态来源持久化（按会话分存）
                .sessionAlive(sessions::exists)                    // 示例：查会话存储，勿查重启后未恢复的内存表
                .build())
        .build();
```

```java
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.extension.queue.QueueExtension;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.InputOrigin;
import org.noear.solon.ai.harness.input.InputOutcome;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

public class ImLoopHost {
    private final HarnessEngine engine;
    private final QueueExtension queue;
    /** 会话最近一次的回复路由（定时轮次没有入站消息，只能回到这里） */
    private final Map<String, InputOrigin> routes = new ConcurrentHashMap<>();

    /** engine 已挂好 queue 与 loop；workers 应异步执行，且拒绝提交时抛异常 */
    public ImLoopHost(HarnessEngine engine, Executor workers) {
        this.engine = engine;
        this.queue = engine.getExtension(QueueExtension.class)
                .orElseThrow(() -> new IllegalStateException("queue extension not attached"));

        engine.addProgramDispatcher("im", sid -> sid.startsWith("im-"),
                input -> workers.execute(() -> dispatch(input.getSession(), input)));
    }

    /** 输入入口：/loop 命令与普通消息共用 */
    public void onMessage(AgentSession session, String text, InputOrigin origin) {
        dispatch(session, HarnessInput.of(session, text).origin(origin));
    }

    /** 受理与执行：入站消息与积压续发共用同一个 handle 入口 */
    private void dispatch(AgentSession session, HarnessInput input) {
        String sid = session.getSessionId();
        boolean program = input.isProgram();
        InputOutcome outcome = engine.handle(input);   // 程序输入必须保留原票据
        InputOrigin origin = outcome.isDispatched() ? outcome.getDispatchOrigin() : input.getOrigin();
        if (program) {
            origin = routes.get(sid);   // 程序来源 loop 不是 IM 回复地址
        }
        switch (outcome.getKind()) {
            case TASK:
                try {
                    if (!program && origin != null) routes.put(sid, origin);
                    String text = outcome.call().getContent();
                    if (origin != null && text != null && !text.trim().isEmpty()) reply(origin, text);
                } catch (Throwable e) {
                    // 这里仅处理宿主呈现；不替引擎报告程序轮结局。
                    if (origin != null) reply(origin, "处理失败");
                } finally {
                    outcome.discard();   // 未开流时兜底释放占位；已结算时无影响
                    drain(session);
                }
                break;
            case REPLY:
                routes.put(session.getSessionId(), origin);
                reply(origin, outcome.getCommandOutput());   // /loop 的回执
                drain(session);
                break;
            case DEFERRED:   // 任务（含 loop 的一轮）运行中发来的 /loop：引擎已入积压，空闲后按命令执行
                reply(origin, "当前任务结束后执行（第 " + outcome.getBacklogPosition() + " 位）");
                drain(session);
                break;
            case REJECTED:
                if (!program) reply(origin, outcome.getRejectDetail());
                break;
            case HITL:
            case IGNORED:
                drain(session);
                break;
        }
    }

    private void drain(AgentSession session) {
        queue.drainLoop(session, s -> !engine.status(s).isOccupied(), claim -> {
            dispatch(session, claim.getItem().toInput(session));   // 同一线程：引擎识别为派发轮次
            return true;
        });
    }

    /** 宿主永久删除会话：先通知引擎（loop 会删掉该会话全部任务），再删存储 */
    public void deleteSession(String sessionId) {
        engine.removeSession(sessionId);
        routes.remove(sessionId);
        // ... 移出内存、删除存储
    }

    private void reply(InputOrigin origin, String text) { /* 按 origin 回投渠道 */ }
}
```

示例的回复路由只在内存中；需要重启后继续推送时，请按会话 ID 从宿主存储查找。没有回复路由仍可执行轮次，只不推送。示例省略鉴权、失败呈现和渠道发送重试；这些不应替代引擎对程序轮次的结算。

### 5.5 使用态要点

1. **命令改任务表，调度器投递程序轮**：`/loop`、`loop_add` 与管理态的 `loop.schedule(...)` 共用任务表；命令本身不在本次受理里开流。
2. **程序来源不是回复地址**：L1 要推送结果时在引擎登记派发器，并按会话 ID 查找渠道路由。未认领的轮次会无头运行，而不是跳过。
3. **程序轮不排队**：Loop 先查已有会话并判忙，再以 `DROP` 投递，收件箱与受理入口处理竞态。会话不存在不新建，忙时跳过不计错误。
4. **宿主负责续发用户积压**：Loop 占用会话期间，可排队的用户输入仍可得到 `DEFERRED`。L1 宿主应在已受理轮次终态续发积压，L0 自动处理。别把这条用户队列与 Loop 的 `DROP` 混淆。
5. **`/loop` 在忙时被延后**：它不是忙态旁路命令。任务（包括 loop 自己的一轮）运行中输入的 `/loop remove <id>` 会排队，等这一轮结束后才执行，此时任务已不在运行，命令只删除任务。要立刻停掉正在跑的一轮，宿主先 `engine.interrupt(session, InterruptMode.CANCEL_STREAM)`（程序级取消，不清排队），再 `loop.remove(sid, taskId)`；用户要连排队一起清掉时才用 `InterruptMode.INTERRUPT_ALL` 或 `/interrupt`。命令里"正在执行就停流"的分支只是防御性兜底。
6. **中断不删任务**：`INTERRUPT_ALL` / `CANCEL_STREAM` 只停当前一轮，定时任务照常保留，下次到点继续。
7. **删除会话要先调 `engine.removeSession`**：它回调 `onSessionRemove`，删除该会话的全部任务并注销 job，再由宿主删会话存储。只删存储不会触发任务清理；到点时查不到会话只会跳过，不会重建。
8. **一次性任务不能用命令建**：`/loop` 只支持间隔与 cron；一次性提醒让模型用 `loop_add` 的 `at` 参数，或走管理态 `LoopSpec.at(...)`。

---

## 6. 自己接线（L1）：管理态，用户在界面上操作

用 L0 时，管理接口改为先鉴权、再 `host.admin(tenant).call(sid, LoopExtension.class, 操作)`（3.2 第 5 条），会话存在性与归属由骨架检查；本章的门面语义、结果码、`LoopSpec` / `LoopPatch` / `extra` 的写法照样适用。

管理态不经过 `handle`：面板上的每个按钮对应一个宿主接口，接口直接调用 `LoopExtension` 门面。loop 门面只按 `sessionId` 字符串寻址，不需要会话对象。

### 6.1 界面动作与门面对照

写操作统一返回 `org.noear.solon.ai.harness.HarnessResult<T>`：`isOk()` 时 `getValue()` 为结果，失败时按 `getCode()` 映射状态、`getDetail()` 为原因。业务失败不再抛异常，也没有 `boolean` / `null` 哨兵值。

| 界面动作 | 门面调用 | 成功（OK） | 失败码（建议的 HTTP 映射） |
|---|---|---|---|
| 本会话任务列表 | `loop.list(sid)` | `List<LoopTask>`，用 `toMap()` 渲染 | —（读操作） |
| 全部会话任务 | `loop.listAll()` | `Map<sessionId, List<LoopTask>>` | — |
| 查看单个（编辑回填） | `loop.get(sid, taskId)` | `LoopTask` | null → 404 |
| 新建 | `loop.schedule(sid, LoopSpec...)` | 值为 `LoopTask`（`getId()` 即 taskId） | `INVALID` → 400；`FULL`（总数或配额达上限）→ 429 |
| 编辑 | `loop.update(sid, taskId, LoopPatch...)` | 值为修改后的 `LoopTask` | `NOT_FOUND` → 404；`INVALID` → 400（原任务不变） |
| 暂停 / 恢复 | `loop.pause(sid, taskId)` / `loop.resume(sid, taskId)` | 无值 | `NOT_FOUND` → 404 |
| 立即执行一轮 | `loop.trigger(sid, taskId)` | 无值 | `NOT_FOUND` → 404 |
| 删除 | `loop.remove(sid, taskId)` | 无值 | `NOT_FOUND` → 404 |
| 清空本会话 | `loop.removeAll(sid)` | 无值 | — |

所有写操作在多节点部署下还可能返回 `NOT_OWNER`（会话由其它节点持有，`getOwner()` 为持有者，宿主转发）。界面上的「启停开关」由宿主按 `isEnabled()` 选择 `pause` 或 `resume`，插件不提供 `toggle`。

### 6.2 完整示例：管理接口

```java
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.HarnessResult;
import org.noear.solon.ai.harness.InterruptMode;
import org.noear.solon.ai.harness.extension.loop.LoopExtension;
import org.noear.solon.ai.harness.extension.loop.LoopPatch;
import org.noear.solon.ai.harness.extension.loop.LoopSpec;
import org.noear.solon.ai.harness.extension.loop.LoopTask;
import org.noear.solon.annotation.*;
import org.noear.solon.core.handle.Result;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Controller
@Mapping("/admin/loop")
public class LoopAdminController {
    @Inject
    HarnessEngine engine;

    private LoopExtension loop() {
        return engine.getExtension(LoopExtension.class)
                .orElseThrow(() -> new IllegalStateException("loop extension not attached"));
    }

    /** 避免创建无效任务：会话不存在时到点只会跳过，不会新建；宿主还须另做鉴权 */
    private boolean sessionExists(String sessionId) {
        return sessionId != null && engine.getSessionOrNull(sessionId) != null;
    }

    @Get
    @Mapping("list")
    public Result<List<Map<String, Object>>> list(@Param("sessionId") String sessionId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (LoopTask t : loop().list(sessionId)) {
            rows.add(t.toMap());                        // 标准视图：id、prompt、cron/intervalMinutes、enabled、running……
        }
        return Result.succeed(rows);
    }

    @Get
    @Mapping("all")
    public Result<List<Map<String, Object>>> all() {
        List<Map<String, Object>> rows = new ArrayList<>();
        loop().listAll().forEach((sid, tasks) -> tasks.forEach(t -> {
            Map<String, Object> row = t.toMap();
            row.put("sessionId", sid);                  // 跨会话列表需要带上 sessionId 供后续操作
            rows.add(row);
        }));
        return Result.succeed(rows);
    }

    @Post
    @Mapping("add")
    public Result<String> add(@Param("sessionId") String sessionId,
                              @Param("prompt") String prompt,
                              @Param(value = "intervalMinutes", required = false) Integer intervalMinutes,
                              @Param(value = "cron", required = false) String cron,
                              @Param(value = "at", required = false) String at,        // 如 2026-12-05T18:00
                              @Param(value = "oneShot", required = false) Boolean oneShot,
                              @Param(value = "runNow", required = false) Boolean runNow) {
        if (!sessionExists(sessionId)) return Result.failure(404, "Session not found");
        // 请求参数原样交给规格：null（及空白 cron）即未设置；优先级 at > cron > everyMinutes
        HarnessResult<LoopTask> r = loop().schedule(sessionId, LoopSpec.of(prompt)
                .everyMinutes(intervalMinutes)
                .cron(cron)
                .at(at == null || at.isEmpty() ? null : LocalDateTime.parse(at))
                .oneShot(oneShot)
                .runNow(runNow));
        return r.isOk() ? Result.succeed(r.getValue().getId()) : toFailure(r);
    }

    @Post
    @Mapping("update")
    public Result<Map<String, Object>> update(@Param("sessionId") String sessionId,
                                              @Param("taskId") String taskId,
                                              @Param(value = "prompt", required = false) String prompt,
                                              @Param(value = "intervalMinutes", required = false) Integer intervalMinutes,
                                              @Param(value = "cron", required = false) String cron,
                                              @Param(value = "runNow", required = false) Boolean runNow) {
        // null = 保持原值；cron 传 "" = 清除 cron、回到固定间隔
        HarnessResult<LoopTask> r = loop().update(sessionId, taskId, LoopPatch.create()
                .prompt(prompt)
                .everyMinutes(intervalMinutes)
                .cron(cron)
                .runNow(runNow));
        return r.isOk() ? Result.succeed(r.getValue().toMap()) : toFailure(r);
    }

    /** 启停开关：按当前状态选择 pause / resume */
    @Post
    @Mapping("toggle")
    public Result<Void> toggle(@Param("sessionId") String sessionId, @Param("taskId") String taskId) {
        LoopTask t = loop().get(sessionId, taskId);
        if (t == null) return Result.failure(404, "Task not found");
        HarnessResult<Void> r = t.isEnabled() ? loop().pause(sessionId, taskId) : loop().resume(sessionId, taskId);
        return r.isOk() ? Result.succeed() : toFailure(r);
    }

    @Post
    @Mapping("trigger")
    public Result<Void> trigger(@Param("sessionId") String sessionId, @Param("taskId") String taskId) {
        LoopTask t = loop().get(sessionId, taskId);
        if (t == null) return Result.failure(404, "Task not found");
        if (!t.isEnabled()) return Result.failure(400, "Task is paused");   // 已暂停的任务触发后会被守卫放弃
        HarnessResult<Void> r = loop().trigger(sessionId, taskId);          // 异步执行，会话忙时本轮放弃
        return r.isOk() ? Result.succeed() : toFailure(r);
    }

    @Post
    @Mapping("remove")
    public Result<Void> remove(@Param("sessionId") String sessionId,
                               @Param("taskId") String taskId,
                               @Param(value = "stopRunning", required = false) Boolean stopRunning) {
        LoopTask t = loop().get(sessionId, taskId);
        if (t == null) return Result.failure(404, "Task not found");
        if (Boolean.TRUE.equals(stopRunning) && t.isRunning()) {
            // 与 /loop remove 同语义：程序级取消，只停这一轮；不清排队、不写「用户已取消」
            AgentSession session = engine.getSessionOrNull(sessionId);
            if (session != null) engine.interrupt(session, InterruptMode.CANCEL_STREAM);
        }
        HarnessResult<Void> r = loop().remove(sessionId, taskId);
        return r.isOk() ? Result.succeed() : toFailure(r);
    }

    /** 结果码 → HTTP（各宿主按自己的协议映射即可） */
    private static <T> Result<T> toFailure(HarnessResult<?> r) {
        switch (r.getCode()) {
            case NOT_FOUND: return Result.failure(404, r.getDetail());
            case INVALID:   return Result.failure(400, r.getDetail());
            case FULL:      return Result.failure(429, r.getDetail());
            case NOT_OWNER: return Result.failure(409, "owned by " + r.getOwner());
            default:        return Result.failure(500, String.valueOf(r.getCode()));
        }
    }
}
```

### 6.3 新建：LoopSpec 的几种调度

```java
// 固定间隔：[1, 1440] 分钟；everyMinutes(null) = 缺省 5 分钟
loop.schedule(sid, LoopSpec.of("check deploy").everyMinutes(15));

// 每 10 分钟，并在创建后立即跑首轮
loop.schedule(sid, LoopSpec.of("检查 CI 是否通过").everyMinutes(10).runNow(true));

// 记下任务的语言（用户界面语言）：之后每一轮都按它执行
loop.schedule(sid, LoopSpec.of("check the build").everyMinutes(10).locale(Locale.ENGLISH));

// cron：6 或 7 位（秒 分 时 日 月 周 [年]），日与周必须有一个为 ?
loop.schedule(sid, LoopSpec.of("daily report").cron("0 0 22 * * ?"));

// cron + 一次性：到点触发通过前置守卫并取得运行标记后，结算即删除（见 1.2）
loop.schedule(sid, LoopSpec.of("年终提醒").cron("0 0 9 31 12 ? 2026").oneShot(true));

// 一次性时刻（服务器本地时间），自动转为带年份的 7 位 cron 并标记 oneShot
loop.schedule(sid, LoopSpec.of("remind me").at(LocalDateTime.of(2026, 12, 5, 18, 0)));
```

调度方式优先级 `at > cron > everyMinutes`。校验失败返回 `INVALID`，任务总数或会话配额达上限返回 `FULL`，失败时不会留下半个任务。

### 6.4 编辑：update + LoopPatch

```java
// null = 保持原值；启停、迭代、最近结果、一次性属性与扩展字段都保留
HarnessResult<LoopTask> u = loop.update(sid, taskId, LoopPatch.create()
        .prompt(req.prompt)            // null 或空白 = 保持
        .everyMinutes(req.interval)    // null = 保持；越界时 update 返回 INVALID
        .cron(req.cron)                // null = 保持；"" = 清除 cron，回到固定间隔
        .runNow(req.runNow));          // null = 保持

// 从 cron 切回固定间隔
loop.update(sid, taskId, LoopPatch.create().cron("").everyMinutes(30));
```

非法补丁返回 `INVALID`，原任务保持不变（先校验、后替换）。任务正在执行时也可以修改：新版本不会与在途那一轮并发，本轮结果记到新版本上，不需要先停。

### 6.5 宿主扩展字段（extra）

面板常需要给任务挂上自己的元数据（如所属自动化、显示名），用扩展字段：

```java
import org.noear.snack4.ONode;

HarnessResult<LoopTask> scheduled = loop.schedule(sid, LoopSpec.of("日报")
        .cron("0 0 18 * * ?")
        .extra("automation", new ONode().set("id", "a1").set("name", "日报")));
// 以下假定 scheduled.isOk() 为 true。
LoopTask t = scheduled.getValue();

String name = t.getExtra("automation").get("name").getString();

// 只改列出的键；value 为 null 表示删除该键
loop.update(sid, t.getId(), LoopPatch.create()
        .extra("automation", new ONode().set("id", "a2"))
        .extra("legacy", null));
```

扩展字段随任务原样持久化（插件不解析），`toMap()` 不含扩展字段，需要展示时由宿主自行追加；键为空或与核心字段同名时抛 `IllegalArgumentException`。

### 6.6 刷新界面

loop 没有状态监听器。面板刷新靠重新读取：`list` / `listAll` 返回的快照里有 `running`（是否正在执行）、`enabled`（被连续失败自动停用后为 false）、`currentIteration`、`lastResult`、`lastExecutedAt`。徽章计数可用状态键：

```java
int count = engine.status(session).get(LoopExtension.STATUS_TASKS); // 本会话任务数（含已暂停）
boolean active = loop.hasActiveTasks();                             // 是否有启用中的任务（闲置回收判定用）
```

### 6.7 管理态要点

1. **先校验会话、先鉴权**：门面不经 `handle` 受理，不校验作用域或会话是否存在；写操作检查多节点归属（`NOT_OWNER`，宿主按 `getOwner()` 转发）。多租户管理接口应先自行鉴权并确认会话存在（L0 见第 3 章）。给不存在的会话建任务不会新建会话，触发时查不到会话就跳过。
2. **不需要判忙**：管理接口随时可调。会话忙时到点的一轮会被放弃（不计错误），等下一次到点。
3. **立即执行可能被放弃**：`trigger` 返回 `OK` 只表示已发起异步尝试，不保证开轮。任务暂停、会话不存在或正忙等情况仍会跳过。
4. **删除不会中断正在跑的一轮**：`remove` 只删任务；需要"停止并删除"时，先 `engine.interrupt(session, InterruptMode.CANCEL_STREAM)` 再 `remove`（示例的 `stopRunning`）。不要用 `InterruptMode.INTERRUPT_ALL`：它会清空该会话 queue 里的排队消息，并在历史里写「用户已取消」。
5. **自动停用后需手动恢复**：连续失败达阈值后任务 `enabled = false`，面板上应显示为"已停用"，`resume` 会清零计数并重新调度。
6. **修改不会立即执行**：`LoopPatch.runNow` 只更新记录上的标志，立即首轮只在创建时生效；想立刻跑一轮用 `trigger`。
7. **一次性任务只能通过 `schedule` 或 `loop_add` 创建**：`LoopPatch` 不能把普通任务改成一次性。

---

## 7. 配置说明

### 7.1 Builder 选项

| 方法 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `store(source, dir[, legacyFile])` | `MountSource`, `String`, `String` | 不设置（只在内存） | 任务存储来源与来源内**目录**，按会话分存为 `<dir>/<encode(sessionId)>.json`，变更只重写该会话的文件；建议 `dir = "loop"`（在引擎缺省受保护名单内，其它名字要加进 `protectedStatePaths`）；`legacyFile`（如 `"tasks.json"`）存在时首次加载拆分迁移，旧文件改名为 `.migrated-<时间戳>`；`source` 为 null = 只在内存；`source` 非 null 而 `dir` 为空时 `build()` 抛 `IllegalArgumentException` |
| `store(dir)` | `String` | 不设置（只在内存） | 存到引擎状态来源（`engine.getStateSource()`）内的 `dir` 目录，**挂接时才取来源**，构建期装配不必先拿到引擎；引擎没有状态来源时只在内存；不支持旧单文件迁移；`dir` 为空或空白时立即抛 `IllegalArgumentException`。与上一行互相覆盖，以最后一次调用为准 |
| `quota(sessionIdToLimit)` | `ToIntFunction<String>` | 不限 | 按会话（租户）的任务数上限，≤0 = 不限；异常按不限处理，`maxTasks` 总量仍生效 |
| `sessionAlive(predicate)` | `Predicate<String>` | 恒 `true` | 加载时孤儿判定：返回 false 的会话其任务不再恢复并从存储删除；谓词抛异常按存在处理；传 null 忽略 |
| `maxErrors(supplier)` | `IntSupplier` | `() -> 3`（`DEFAULT_MAX_ERRORS`） | 任务级连续失败阈值，每次实时读取，实际取值不小于 1；传 null 忽略 |
| `maxTasks(max)` | `int` | `200`（`DEFAULT_MAX_TASKS`） | 本扩展实例任务总量上限（跨全部会话），小于 1 时取 1 |
| `triggerWrapper(wrapper)` | `UnaryOperator<Runnable>` | 无（原样执行） | 包装每一轮执行（调度线程无宿主上下文时用于打标）；包装结果为 null 时退回原 Runnable |
| `jobManager(jobManager)` | `IJobManager` | `JobManager.getInstance()` | 自备调度器；显式传 null 不注册 job、不告警，不禁用手动 `trigger` |

### 7.2 LoopSpec（创建参数）

入口：`LoopSpec.of(String prompt)`。所有可选项都接受 null。

| 方法 | 类型 | 默认 | 规则 |
|---|---|---|---|
| `of(prompt)` | `String` | 必填 | 为空或空白抛 `IllegalArgumentException`；保存前 trim |
| `everyMinutes(minutes)` | `Integer` | 5（`DEFAULT_INTERVAL_MINUTES`） | 须在 [1, 1440]，越界时 `schedule` 返回 `INVALID`；设置了 cron 或 at 时不生效 |
| `cron(cron)` | `String` | 不用 | null/空白 = 不用；6 或 7 位；无法解析或已无未来触发时刻时 `schedule` 返回 `INVALID` |
| `at(at)` | `LocalDateTime` | 不用 | 服务器本地时间，须为未来时刻；转为 `0 分 时 日 月 ? 年`，自动 oneShot |
| `oneShot(oneShot)` | `Boolean` | false | 为 true 时必须有 at 或 cron |
| `runNow(runNow)` | `Boolean` | false | 创建后立即执行首轮（仅固定间隔生效）；与一次性互斥 |
| `locale(locale)` | `Locale` | 不指定（跟随引擎） | 每轮写入程序输入；随任务持久化，可用 `LoopPatch.locale` 修改 |
| `extra(key, value)` | `String`, `ONode` | 无 | 宿主扩展字段；value 为 null 表示不写；键非法抛异常 |

`schedule` 时统一校验，失败返回 `INVALID`（`getDetail()` 为原因）：prompt 为空、间隔越界、at 不是未来时刻、一次性却没有 at/cron、一次性又要求 runNow、cron 无法解析或已无未来触发时刻、sessionId 为空。扩展字段键非法在调用 `extra` 时即抛出。

### 7.3 LoopPatch（修改参数）

入口：`LoopPatch.create()`。

| 方法 | 类型 | null 语义 | 其它规则 |
|---|---|---|---|
| `prompt(prompt)` | `String` | 保持 | 空白同样视为保持；保存前 trim |
| `everyMinutes(minutes)` | `Integer` | 保持 | 越界 [1, 1440] 时 `update` 返回 `INVALID` |
| `cron(cron)` | `String` | 保持 | 空串 = 清除 cron、回到固定间隔；新 cron 无法解析或不可触发时 `update` 返回 `INVALID` |
| `runNow(runNow)` | `Boolean` | 保持 | 只更新记录上的标志；修改不会触发立即执行（立即首轮只在创建时生效） |
| `extra(key, value)` | `String`, `ONode` | value 为 null = 删除该键 | 只改列出的键；键非法抛异常 |
| `locale(locale)` | `Locale` | 保持 | 修改后各轮使用新语言；不调用或传 null 保持旧值，不能用 null 清除已指定的语言 |

保留不变：任务 ID、创建时间、启停状态、迭代数、最近结果、一次性属性、未列出的扩展字段。修改后若任务为启用状态，会以新定义重新注册 job；cron 在注册时已不可触发则任务被自动停用并记 WARN。

### 7.4 LoopTask（只读快照）

`LoopTask` 对宿主只读：无公开构造器，无公开修改方法。

| 读取方法 | 类型 | 说明 |
|---|---|---|
| `getId()` | `String` | 任务 ID（新任务为 32 位小写 hex，`HarnessIds.newId()`） |
| `getPrompt()` | `String` | 每轮执行的提示词 |
| `getIntervalMinutes()` | `int` | 固定间隔分钟数（cron 模式下忽略） |
| `getCron()` | `String` | cron 表达式，可能为 null |
| `isCronMode()` | `boolean` | cron 非空即为 cron 模式 |
| `getCreatedAt()` | `Instant` | 创建时间 |
| `isRunNow()` | `boolean` | 是否创建后立即执行 |
| `isOneShot()` | `boolean` | 是否一次性 |
| `isEnabled()` | `boolean` | 是否启用（false = 已暂停或被自动停用） |
| `isCancelled()` | `boolean` | 是否已删除 |
| `isRunning()` | `boolean` | 是否正在执行（瞬态） |
| `getCurrentIteration()` | `int` | 成功轮次数 |
| `getLocale()` | `Locale` | 任务指定的语言；null 表示跟随引擎 |
| `getLastResult()` | `String` | 最近一次成功或失败的结果；失败时为 `error [类型]: 信息` |
| `getLastExecutedAt()` | `Instant` | 最近一次记入结果的时间；跳过不更新 |
| `getExtra(key)` | `ONode` | 宿主扩展字段，不存在为 null |
| `toMap()` | `Map<String, Object>` | 标准展示视图 |
| `toONode()` / `fromONode(node)` | `ONode` | 序列化 / 反序列化（不含 sessionId） |

`toMap()` 字段（按顺序，不含扩展字段）：

| 键 | 出现条件 | 值 |
|---|---|---|
| `id` | 总是 | 任务 ID |
| `prompt` | 总是 | 提示词 |
| `intervalMinutes` | 总是 | 间隔分钟 |
| `cron` | 仅 cron 模式 | cron 表达式 |
| `oneShot` / `runNow` / `enabled` / `cancelled` / `running` | 总是 | boolean |
| `currentIteration` | 总是 | int |
| `locale` | 指定了语言时 | 语言标签（如 `en`、`zh-CN`）；缺失 = 跟随引擎 |
| `lastResult` | 有值时 | 最近结果 |
| `lastExecutedAt` | 有值时 | ISO-8601 字符串 |

### 7.5 程序轮结算

`LoopOutcome` 是包内实现（非公开 API），只把引擎的 `RoundResult` 映射为调度器所需的结论。无头执行与宿主认领使用同一套映射，宿主不构造或返回 `LoopOutcome`。

| 引擎结局 | Loop 如何记账 |
|---|---|
| `COMPLETED` | 成功：迭代 +1，更新 `lastResult` 和 `lastExecutedAt`，清零错误计数。最终文本为 null 时记空串，空白文本不作为跳过依据 |
| `FAILED` 且 `isStarted()` 为 true | 失败：记录 `error [类型]: 信息`，计入连续失败并按 1.2 退避或停用 |
| 其余（包括未开始的 `FAILED`、`DROPPED`、`CANCELLED`、`SUSPENDED`、`MAX_TURNS`） | 跳过：不改最近结果和迭代，不增加或清零错误计数 |

Loop 在构造 `HarnessInput.ofProgram` 时写入本轮语言。`/loop` 从命令上下文取语言，`loop_add` 从 `__locale` 取，门面可用 `LoopSpec.locale` 设置；任务未指定时用引擎语言，再回退到全局默认语言。宿主无需重设。

### 7.6 状态键

| 常量 | 定义 | 说明 |
|---|---|---|
| `LoopExtension.STATUS_TASKS` | `SessionStatus.Key.count("loop.tasks")` | 本会话任务数（含已暂停）；经 `engine.status(session).get(...)` 读取，只供展示与宿主业务，内核不读 |

### 7.7 模型工具（LoopTalent）

只挂在顶层请求上（委派不挂）。会话 ID 由框架注入（`__sessionId`），无活跃会话时返回 `ERROR:` 文本。所有成功响应为 JSON，附带 `serverNow`（`yyyy-MM-dd'T'HH:mm:ss`）与 `timezone`，供模型换算相对时间。

| 工具 | 参数 | 说明 |
|---|---|---|
| `loop_add` | `prompt`（必填）；`at`、`intervalMinutes`、`cron`、`oneShot`、`runNow`（可选） | 新增任务，返回 `taskId`、`schedule`（cron 模式含 `cron` 与 `nextFireTime`，否则含 `intervalMinutes`）、`oneShot`、`message` |
| `loop_list` | 无 | 返回 `tasks` 与 `total`；每项含 `taskId`、`prompt`（截断 120 字符）、`cron` 或 `intervalMinutes`、`oneShot`、`enabled`、`running`、`lastExecutedAt`、`lastResult`（截断 300 字符） |
| `loop_control` | `action`（`stop` / `pause` / `resume` / `trigger`）、`taskId` | `stop` 删除任务；`pause` / `resume` 启停；`trigger` 异步执行一轮（已暂停的任务拒绝触发） |

`loop_add` 参数规则：

| 参数 | 格式 / 规则 |
|---|---|
| `at` | `yyyy-MM-ddTHH:mm`（如 `2026-09-05T18:00`），须为未来时刻；提供后忽略 `cron` / `intervalMinutes`，强制 `oneShot=true` |
| `intervalMinutes` | 固定间隔，默认 5；提供 `cron` 时以 `cron` 为准 |
| `cron` | 工具描述引导模型写 7 位（秒 分 时 日 月 周 年）；实际校验与宿主相同（6 或 7 位） |
| `oneShot` | 默认 false；为 true 时必须有 `at` 或 `cron` |
| `runNow` | 默认 false；与 `oneShot=true` 互斥 |

### 7.8 /loop 命令（LoopCommand）

语法见 5.1，命令边界见 5.2。

---

## 8. 持久化格式与兼容

存储内容（`store` 指定目录下每个会话一个文件，如 `loop/web-xxx.json`；单个文件损坏只影响该会话）：

```json
{
  "version": 2,
  "tasks": [
    {
      "id": "3f2a...（32 位 hex）",
      "prompt": "daily report",
      "intervalMinutes": 5,
      "cron": "0 0 22 * * ?",
      "createdAt": "2026-11-06T02:00:00Z",
      "autoInterval": false,
      "cancelled": false,
      "enabled": true,
      "lastResult": "...",
      "lastExecutedAt": "2026-11-06T14:00:00Z",
      "currentIteration": 3,
      "oneShot": true,
      "automation": { "id": "a1" },
      "sessionId": "web-1"
    }
  ]
}
```

| 规则 | 说明 |
|---|---|
| 写入时机 | 每次变更（创建、修改、启停、删除、一轮结束、出错）按内存快照落盘，只重写内容有变化的会话文件（每个文件整体写入）；写入串行化；扩展摘除后不再写盘 |
| 可选字段 | `cron`、`lastResult`、`lastExecutedAt`、`locale` 有值才写；`runNow`、`oneShot` 仅为 true 时写 |
| 不持久化 | 运行锁 `running`、连续错误计数 |
| 读取缺省 | 缺 `enabled` 视为 true；缺 `currentIteration` 为 0；缺 `runNow` / `oneShot` / `cancelled` / `autoInterval` 为 false |
| 必填字段 | `id`、`prompt`、`intervalMinutes`、`createdAt`；缺失则解析失败，按外来条目处理 |
| 本插件条目 | `type` 缺省、为空、`LOOP` 或 `HEARTBEAT`（历史取值，不区分大小写） |
| 外来条目 | 其它 `type`（如 `GOAL`）、缺 `sessionId`、解析失败的条目：不参与调度，之后每次写入都原样写回 |
| 扩展字段 | 不认识的顶层字段收进 extras，原样写回 |
| 已删除任务 | `cancelled` 的任务不写入；加载时也不恢复 |
| 旧 ID | 新任务为完整 32 位 hex ID；历史数据中的短 ID（如 8 位截断 ID）仍按原值加载与寻址 |
| 孤儿清理 | 加载时 `sessionAlive` 返回 false 的会话，其任务被删除并写回存储（外来条目保留，不会以空快照清空） |
| 损坏文件 | 内容无法解析或结构不对（根不是对象、无 `tasks` 数组）：先改名备份为 `<path>.corrupt-<毫秒时间戳>`，再按空列表继续 |
| 只读模式 | 读取发生 IO 错误，或损坏文件备份失败：本进程不再写入，避免覆盖可救回的数据 |
| 空文件 | 空白内容视为无任务，不备份 |
| 原子性 | 取决于来源的 `MountCapabilities#isAtomicWrite()` |

加载在 `onAttach` 中进行且幂等；扩展摘除（`onDetach`）后允许再次挂接时重新加载。

---

## 9. API 速查

| 方法 | 返回 | 时态 | 说明 |
|---|---|---|---|
| `LoopExtension.builder()` | `Builder` | 装配 | 构建入口 |
| `schedule(sessionId, LoopSpec)` | `HarnessResult<LoopTask>` | 管理（`/loop`、`loop_add` 同一张表） | 新建并调度；`INVALID` / `FULL` / `NOT_OWNER` |
| `update(sessionId, taskId, LoopPatch)` | `HarnessResult<LoopTask>` | 管理 | 按补丁修改；`NOT_FOUND` / `INVALID` |
| `pause(sessionId, taskId)` | `HarnessResult<Void>` | 管理（对应 `/loop pause`） | 暂停；`NOT_FOUND` |
| `resume(sessionId, taskId)` | `HarnessResult<Void>` | 管理（对应 `/loop resume`） | 恢复并清零错误计数；`NOT_FOUND` |
| `trigger(sessionId, taskId)` | `HarnessResult<Void>` | 管理 | 立即异步执行一轮；`NOT_FOUND` |
| `remove(sessionId, taskId)` | `HarnessResult<Void>` | 管理（对应 `/loop remove`） | 删除（不停在途一轮）；`NOT_FOUND` |
| `removeAll(sessionId)` | `HarnessResult<Void>` | 管理（对应 `/loop clear`） | 删除本会话全部任务；`NOT_OWNER` |
| `get(sessionId, taskId)` | `LoopTask` | 管理 | 不存在为 null |
| `list(sessionId)` | `List<LoopTask>` | 管理 | 本会话全部任务（含已暂停） |
| `listAll()` | `Map<String, List<LoopTask>>` | 管理 | 全部会话，按 sessionId 排序 |
| `hasActiveTasks()` | `boolean` | 运维 | 是否存在启用且未删除的任务 |
| `setEnabled(Boolean)` | `void` | 运维 | 只开关模型工具 |
| `STATUS_TASKS` | `SessionStatus.Key<Integer>` | — | 会话任务数状态键 |
| `DEFAULT_MAX_TASKS` / `DEFAULT_MAX_ERRORS` | `int` | — | 200 / 3 |
| `LoopSpec.DEFAULT_INTERVAL_MINUTES` | `int` | — | 5 |

---

## 10. 注意事项

1. **推荐构建期用 `Builder.extensionAdd(...)` 装配**：STANDALONE / SERVER 通用；运行期装配限制见 4.1。L0 的派发器在 Host 首次取到引擎时登记，不依赖 Loop 插件是否已挂接（第 3 章）。
2. **会话忙时本轮直接放弃**：不排队、不计错误、不因忙重试。一次性任务是否删除取决于跳过发生在投递前还是投递后（见 1.2）。
3. **同一任务不会并发**：上一轮未结算时，重叠触发不会再开一轮。
4. **一次性任务**：到点轮取得运行标记后，无论结算结果如何都清理触发它的版本；手动触发和重试不消耗配额（见 1.2）。
5. **`runNow` 只在创建时生效**：加载恢复、恢复启用、修改后重新注册时都按完整间隔延迟首轮；cron 模式下 `runNow` 不起作用。
6. **cron 在恢复路径不会拒绝**：加载、修改、恢复启用时若 cron 已无未来触发时刻，任务被自动停用并记 WARN；创建入口则直接拒绝（`schedule` 返回 `INVALID`，`/loop` 与 `loop_add` 回报错误）。
7. **自动停用后需手动恢复**：连续失败达阈值后任务 `enabled=false`，调用 `resume` 会清零计数并重新调度。
8. **时间为服务器本地时区**：`at`、cron、`loop_add` 的 `serverNow` 均基于 JVM 默认时区。
9. **删除会话**：经 `engine.removeSession(sessionId)` 触发 `onSessionRemove`，自动删除该会话全部任务；L0 下用 `host.closeSession(...)`（见 [host README §7.2](../solon-ai-harness-host/README.md#72-会话的开通与删除)）。
10. **无 JobManager**：不自动触发；测试可显式 `jobManager(null)`，需要试跑时仍可手动 `trigger`。
11. **`setEnabled(false)` 不停任务，也没有「只关命令」的开关**：只关闭 `loop_*` 工具，`/loop`、门面与已有任务继续运行；要停任务请 `pause` / `remove`。Builder 没有 `commandEnabled` 之类的选项，`onAttach` 里总会注册 `/loop`（幂等）；不想提供 loop 能力就不装配本插件。`engine.setExtensionEnabled(loop, false)` 对本插件的效果与 `loop.setEnabled(false)` 相同（另外会重建主代理），但它同样受 `runtimeMutable` 限制（SERVER 模式 build 之后抛 `IllegalStateException`），且未加入引擎的扩展会先被加入再直接返回；初始就停用工具时，在装配前调 `loop.setEnabled(false)`。
12. **程序输入**：来源为 `LoopExtension.SOURCE_LOOP`（`"loop"`）；提示词不按命令识别，但会解析开头的 `@子代理`（提示词就是用户写的原文，`@reviewer 检查昨天的提交` 会交给 reviewer 执行，各入口一致）；无人认领时由引擎无头执行。任务记账统一依据 `RoundResult`（7.5）。
13. **只有 builder**：`LoopExtension` 没有公开构造器，统一 `LoopExtension.builder()...build()`；job 名前缀按实例自动生成，无需传标识（1.2）。
