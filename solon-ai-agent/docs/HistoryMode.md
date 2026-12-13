# HistoryMode 会话历史模式说明

> **模块**: `solon-ai-agent`
> **包名**: `org.noear.solon.ai.agent.history`
> **版本**: 4.2.0+
> **注解**: `@Preview("4.2.0")`（4.2.x 内可能还有调整）
> **适用**: 只对 `ReActAgent` 生效；`SimpleAgent`、`TeamAgent` 不受影响

## 一、它解决什么问题

一轮对话结束后，会话主消息流里只留下「用户提问 + 最终答复」。下一轮开始时，如果只把这些交给模型，模型就不知道上一轮读过哪些文件、调过哪些工具、看到了什么结果，「接着改刚才那个文件」这类追问容易丢上下文。

历史模式决定：**新一轮开始时，往轮对话回放到什么程度**。四种内置模式从简到繁：

| 模式 | `code()` | 往轮回放什么 | 需要记录到 | 工厂方法 |
|---|---|---|---|---|
| `SIMPLE`（缺省） | `simple` | 用户提问 + 最终答复 | `FINAL` | `HistoryPolicies.simple()` |
| `DIGEST` | `digest` | 上面 + 每轮一段工具记录 | `DIGEST` | `HistoryPolicies.digest()` |
| `TIERED` | `tiered` | 越近越全：近几轮完整、之后摘要、更早只留问答 | `FULL` | `HistoryPolicies.tiered()` |
| `FULL` | `full` | 用户提问 + 完整的工具调用与结果 + 最终答复 | `FULL` | `HistoryPolicies.full()` |

所有模式每轮都带用户提问与最终答复，区别只在附带多少工具过程。

---

## 二、相关类型一览

| 类型 | 作用 | 说明 |
|---|---|---|
| `HistoryMode` | 模式名字（枚举） | 只是名字，不带参数；用于界面展示与持久化 |
| `HistoryPolicy` | 策略接口 | 真正干活的对象：`requiredLevel()` 管「写」，`load(ctx)` 管「读」 |
| `HistoryPolicies` | 内置策略工厂 | `simple()` / `digest()` / `tiered()` / `full()`，`of(mode)`、`modeOf(policy)` |
| `TieredHistoryPolicy` | digest / tiered / full 的共同实现 | 不可变，每个设置方法返回新实例 |
| `HistoryLevel` | 一轮记录到哪一档 | `FINAL` < `DIGEST` < `FULL` |
| `HistoryLoadContext` | 加载时的上下文 | 会话、窗口、工具调用风格、工具是否可用、压缩阈值、本轮 runId |
| `RunJournal` | 会话旁路日志 | 按轮保存完整的工具过程，不进主消息流 |

**模式与档位的区别**：`HistoryMode` 管「读」（下一轮怎么回放），`HistoryLevel` 管「写」（这一轮记多少）。一轮记多少由**这一轮**生效策略的 `requiredLevel()` 决定，下一轮能回放到什么程度，以往轮当时记下的档位为上限。

---

## 三、四种模式逐项说明

### 3.1 SIMPLE：精简（缺省）

- **回放**：往轮的用户提问与最终答复；助手消息只保留文本与媒体（推理内容、工具调用、方言协议状态都去掉）。
- **截取**：按 `sessionWindowSize` 条数截取，交给会话的 `getLatestMessages(n)`（内置会话会把起点退到用户消息、补全工具调用链）。`ReActAgent` 缺省 8 条，harness 引擎缺省 12 条。
- **对齐**：截断起点按块跳动（块长为窗口的一半，2 ~ 8 条），同一块内历史前缀只追加不改写，便于命中模型的前缀缓存（未对齐时会话超过窗口后每轮起点都后移，历史整段失去缓存）。实际带的条数在 `sessionWindowSize` 到 `sessionWindowSize + 块长 - 1` 之间：harness 缺省 12 条、块长 6，即 12 ~ 17 条，一问一答时每 3 轮才跳一次。
- **记录**：`FINAL`，不写工具记录与旁路日志。
- **适合**：问答、闲聊、前后无关的任务；最省 token。
- **代价**：下一轮看不到上一轮查过、改过什么。
- **其它**：除起点对齐外，请求与旧版本一致；也是其它策略加载失败时的兜底；没有可调参数。

### 3.2 DIGEST：摘要

- **回放**：每轮的用户提问 + 最终答复，答复后附一段工具记录（不回放完整的工具结果）：

  ```text
  已经把超时改成 30 秒。

  <tool-log note="historical tool calls of this turn, results may be outdated">
  - read({"file_path":"src/App.java"}) -> package demo; ...
  - edit({"file_path":"src/App.java",...}) -> 文件 src/App.java 成功完成 1 处修改。
  </tool-log>
  ```

  每次工具调用一行：参数最多 200 字符、结果最多 300 字符；每轮最多 30 行、总共 2000 字符，超出写 `- ... (N more)`。
- **记录**：`DIGEST`，工具记录存在最终答复的元数据里（元数据不会发给模型），任何会话实现都支持。
- **适合**：多轮连续的任务，想要连续性又不想多花 token。
- **参数**：`fullRuns=0, digestRuns=max`。

### 3.3 TIERED：分层

- **回放**：越近的轮次带得越全。缺省最近 3 轮完整回放，之后 10 轮按摘要，更早的只留问答，最多 50 轮。
- **记录**：`FULL`（`fullRuns=0` 时 `DIGEST`；`fullRuns=0, digestRuns=0` 时 `FINAL`）。
- **适合**：编码类长会话，兼顾近期细节与 token 花费（推荐）。
- **归属**：只要参数既不是「全部完整」也不是「全部摘要」，都算 TIERED。例如 `full().fullRuns(3)`、`digest().digestRuns(5)` 都属于 TIERED。

### 3.4 FULL：完整

- **回放**：每轮完整回放工具调用与结果（按原来的调用顺序还原成 assistant(tool_calls) + tool 消息；文本风格为 Observation 消息）。
- **记录**：`FULL`，需要会话支持旁路日志；不支持时这一轮只记到 `DIGEST`，回放时也只能到工具记录。
- **适合**：追问高度依赖往轮细节、token 充足的场景。
- **代价**：最费 token；超出预算时从最旧的轮次开始降档（见 5.3）。
- **参数**：`fullRuns=max`。

---

## 四、使用

### 4.1 配置在智能体上

```java
ReActAgent agent = ReActAgent.of(chatModel)
        .sessionWindowSize(12)                                       // 只对 simple 按条数截取；0 表示所有模式都不带历史
        .historyPolicy(HistoryPolicies.tiered())                     // 不配时为 simple
        .build();
```

### 4.2 单次请求覆盖

```java
agent.prompt("接着改刚才那个文件")
        .session(session)
        .options(o -> o.historyPolicy(HistoryPolicies.full()))      // 只对这一轮新消息生效
        .call();
```

### 4.3 调参数

`digest()`、`tiered()`、`full()` 都返回 `TieredHistoryPolicy`：

```java
TieredHistoryPolicy policy = HistoryPolicies.tiered()
        .fullRuns(5)                    // 最近 5 轮完整
        .digestRuns(20)                 // 再往前 20 轮按摘要
        .maxRuns(80)                    // 最多回放 80 轮
        .maxTokensPercent(40)           // 历史最多占压缩阈值的 40%
        .oldToolResultMaxChars(1000)    // 超预算时，较早轮次的单个工具结果先截到 1000 字符
        .alignStep(4);                  // 分层边界每 4 轮跳动一次
```

| 参数 | `digest` / `tiered` / `full` 缺省 | 说明 |
|---|---|---|
| `fullRuns(int)` | `0` / `3` / 全部 | 最近几轮完整回放（`TieredHistoryPolicy.UNLIMITED` 表示全部） |
| `digestRuns(int)` | 全部 / `10` / `0` | 完整回放之后，再往前几轮按「结论 + 工具记录」回放 |
| `maxRuns(int)` | `50` | 最多回放的轮数，最小 1 |
| `maxTokensPercent(int)` | `30` | 历史最多占压缩阈值的百分比，`[1, 100]` |
| `oldToolResultMaxChars(int)` | `2000` | 超预算时的中间一级；`0` 表示跳过这一级 |
| `alignStep(int)` | `4` | 分层与丢弃边界的跳动步长（轮），`1` 表示每轮移动 |

负数按 0 处理，超出范围的按边界值处理，不抛异常。

### 4.4 持久化模式名

宿主把「用户选了哪种模式」存进配置时，只存 `code()`，读回时还原成策略：

```java
String code = HistoryMode.TIERED.code();               // "tiered"
HistoryMode mode = HistoryMode.of(code);               // 不区分大小写、忽略首尾空白
HistoryPolicy policy = HistoryPolicies.of(mode);       // 该模式的缺省参数
HistoryMode back = HistoryPolicies.modeOf(policy);     // 反查：内置策略所属模式；自定义策略返回 null
```

- `HistoryMode.of` 遇到 null、空串或无法识别的值（例如旧版本存下的 `final`）一律返回 `SIMPLE`，**永不返回 null**。
- `modeOf` 按参数推导：`fullRuns=max` 为 FULL；`fullRuns=0, digestRuns=max` 为 DIGEST；其余为 TIERED。所以存 `modeOf(policy).code()` 会丢掉自定义参数，需要保留参数时由宿主自己另存。
- `modeOf` 只供界面展示与持久化反查；运行时智能体只调 `policy.load(ctx)`，不按类型分支。

---

## 五、工作原理

### 5.1 记录：主消息流不变，工具过程另存

一轮开始时，按本轮生效策略的 `requiredLevel()` 定下记录档位，随轨迹快照保存（HITL 挂起后哪怕进程重启，恢复执行仍按原档位记录）：

| 档位 | 记录内容 |
|---|---|
| `FINAL` | 只记最终答复（与旧版本一致） |
| `DIGEST` | 另在最终答复的元数据里附一段工具记录 |
| `FULL` | 在 DIGEST 基础上，每个工具调用批次完成时把完整的调用与结果追加到旁路日志 `RunJournal`，并在最终答复上打提交标记 |

所有档位下，会话主消息流的格式都不变（只有用户消息与最终答复），所以回滚到旧版本、`SimpleAgent` / `TeamAgent` 共用会话、界面按主消息流回放都不受影响。

旁路日志由会话实现提供（`AgentSession#getRunJournal()`）：

| 会话实现 | 旁路日志位置 |
|---|---|
| `InMemoryAgentSession` | 内存，随对象回收 |
| `FileAgentSession` | `<dir>/<sessionId>.journal/<runId>.ndjson`，每轮一个文件 |
| `RedisAgentSession` | 每轮一个列表 `<sessionId>:journal:<runId>`，外加索引列表 `<sessionId>:journal:index` |
| 自定义实现 | 缺省返回 null（不支持）：需要 `FULL` 时自动降为 `DIGEST`，首次告警一次 |

- 团队成员（作为 `TeamAgent` 的成员运行）不写会话，只记结论。
- 记录失败只告警，不影响推理。

### 5.2 加载流程

所有模式（含缺省 simple）只有一个加载入口：

1. 新消息到来，本轮用户消息先写入会话并打上本轮 runId。
2. 技能激活、工具就位后，智能体构造 `HistoryLoadContext`，调 `policy.load(ctx)`。
3. 返回的历史放在本轮用户消息之前，并打初心标记（上下文压缩不会裁掉）。

不加载历史的情况：`sessionWindowSize=0`、续流（HITL 恢复、无新消息的再次执行）、作为团队成员运行。

加载出错时告警并退回 simple；simple 自己出错则本轮不带历史。两种情况都不影响本轮执行。

### 5.3 分层策略的加载步骤（digest / tiered / full）

1. **分轮**：按 runId 把主消息流分成若干轮（没有 runId 的旧消息按用户消息的边界分轮），排除本轮。
2. **定档**：按 `fullRuns`、`digestRuns`、`maxRuns` 给每一轮定目标档，再与该轮实际记录的内容取小——没有旁路日志就降为工具记录，没有工具记录就只有结论。所以存量会话可以直接切换模式，不需要迁移。
3. **预算降档**：历史总量不超过 `压缩阈值 × maxTokensPercent%`。超出时从最旧的一块（`alignStep` 轮为一块）开始逐级降：完整 → 截断工具结果 → 结论 + 工具记录 → 只留结论 → 丢弃。没超预算时什么都不截断。
4. **回填**：降完还有余量时，从最近丢弃的块往更旧方向按块补回「只留结论」，放不下即停；`maxRuns` 之外的轮次不补。
5. **投影与清洗**：只有最终定为完整（或截断）档的轮次才读旁路日志；助手消息去掉推理内容与方言协议状态；工具结果里的媒体换成一行 `[N media omitted from history]`。

压缩阈值与上下文压缩同口径：挂了 `ContextCompressionInterceptor` 时取它的 `getTokenThreshold(model)`（模型上下文长度 × 压缩比例），没挂时按它的缺省口径（128000 × 0.8）。按缺省参数算，历史预算约为 `102400 × 30% = 30720` token。

### 5.4 回放的安全规则

一轮的旁路日志在下面任何一种情况下都不完整回放，改为按工具记录（没有则只留结论）回放：

- 主消息流里没有该轮的最终答复，或答复上没有提交标记（崩溃、中断、回退留下的孤立日志）；
- 记录时的工具调用风格（`ReActStyle`）与当前不同；
- 用到的工具已不在当前工具集里；
- 调用与结果对不上（缺结果、多结果）。

HITL 挂起时写下的占位答复不当作最终答复。

### 5.5 缓存友好

分层与丢弃的边界按 `alignStep` 轮跳动，而不是每轮移动一次：同一块内的历史前缀只追加不改写，便于命中模型的前缀缓存。相应地，实际完整回放的轮数在 `fullRuns` 到 `fullRuns + alignStep - 1` 之间浮动，摘要层同理。加载过程是确定性的，同样的会话总是得到同样的输出。

---

## 六、自定义策略

实现 `HistoryPolicy`，要求不可变、线程安全（可在多个会话间共享）。通常包一层内置策略：

```java
public final class NoBashHistoryPolicy implements HistoryPolicy {
    private final HistoryPolicy base = HistoryPolicies.tiered();

    @Override
    public HistoryLevel requiredLevel() {
        return base.requiredLevel();                 // 记录档位转发给内置策略
    }

    @Override
    public List<ChatMessage> load(HistoryLoadContext ctx) {
        List<ChatMessage> list = base.load(ctx);     // 在内置结果上过滤或补充，不能返回 null
        // ...按需过滤
        return list;
    }
}
```

- `requiredLevel()` 要与 `load` 实际需要的内容一致：记得少了回放不出来，记得多了白占存储。
- 包一层 `simple()` 的自定义策略与缺省策略结果一致（智能体不按策略类型分支）。
- 本轮用户消息在加载时已写入会话，自己读会话时按 `ctx.getCurrentRunId()` 排除。
- `HistoryPolicies.modeOf(自定义策略)` 返回 null，界面上需要宿主自行处理。

---

## 七、宿主接入要点

- **会话分叉**：复制主消息流之后调 `FileAgentSession.copyRunJournal(srcDir, srcId, dstDir, dstId)` 复制旁路日志；不复制也不会出错，只是分叉出的会话在往轮只能回放到工具记录。
- **清空与回退**：三个内置会话的 `clear()` 连带清空旁路日志；回退（删掉最终答复）不用额外处理，孤立日志会被忽略。
- **数据留存**：`TIERED` / `FULL` 会把工具输出持久化到会话存储里，涉及敏感数据时请评估后再开启。
- **harness 引擎**：只有引擎级 `Builder.historyPolicy(...)` / `setHistoryPolicy(...)`（下一条新消息生效），没有会话级选择；按轮覆盖走扩展 `onRequestAssemble` 或请求上的 `options`。详见 solon-ai-harness-core README §1.7。

---

## 八、常见问题

**调大 `sessionWindowSize` 为什么没效果？**
它只在 SIMPLE 下按条数截取。其它模式带多少由轮数参数与 token 预算决定，`sessionWindowSize` 只当开关用（0 = 不带历史）。

**会话中途从 SIMPLE 切到 FULL，为什么前几轮还是看不到工具过程？**
往轮当时只记到 `FINAL`，没有可回放的过程。切换后的新轮次按新档位记录，之后才能回放。

**FULL 模式下有些轮次只回放了工具记录？**
可能是超出预算被降档，也可能命中了 5.4 的安全规则（工具已移除、风格变了等），或者会话实现不支持旁路日志。

**配置里存的是旧值 `final` 怎么办？**
`HistoryMode.of("final")` 返回 `SIMPLE`，行为与原来一致；下次保存时写成 `simple` 即可。

**`HistoryLevel.FINAL` 和 `HistoryMode.SIMPLE` 是什么关系？**
前者是记录档位（只记最终答复），后者是模式名。SIMPLE 需要的档位是 FINAL；TIERED 在 `fullRuns=0, digestRuns=0` 时需要的档位也是 FINAL。
