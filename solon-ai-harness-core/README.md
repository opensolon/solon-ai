# solon-ai-harness-core — AI 代理编排引擎

`solon-ai-harness-core` 是 Solon AI 的 **Agent 运行时与编排容器**：把「ReAct 引擎 + 一组 Talent 能力 + 子代理体系 + 命令系统 + 安全策略」装配成一个可直接跑起来的 Agent（默认能力面向编码场景）。

- 包名：`org.noear.solon.ai.harness`
- 本模块**不依赖任何插件**；goal / queue / steer / loop / memory 是独立模块，按需引入、构建期装配（§1.4）

本文只讲**引擎本身**：怎么构建、`HarnessInput` 怎么装配一份输入、`handle` 的两段式怎么用、以及各类场景的完整示例；命令、子代理、工具权限、扩展点、安全、模块结构与常见坑放在后几章。

> 宿主骨架（会话绑定、推送外壳、受理外壳）不在本文范围，见 `solon-ai-harness-host` 模块的 README。
> 需要「更细的受理语义」时看 [docs/ENGINE-L1.md](docs/ENGINE-L1.md)：`handle` 的逐步拆解、四端时序对照、HITL 续流不变量、插件接线。

| 文档 | 内容 |
|---|---|
| [docs/ENGINE-L1.md](docs/ENGINE-L1.md) | 受理 API 详解：`handle` 内部步骤、`InputOutcome` 六态逐项、事件类型、四端时序、停 / 改 / 重排、插件接线 |
| [docs/SAAS.md](docs/SAAS.md) | 服务端（多租户）的引擎侧约定：隔离模型、`DeployMode.SERVER`、作用域、会话归属、存储、容量与上线清单 |
| [docs/hitl.md](docs/hitl.md) | HITL 人工介入：权限规则、干预策略、决策 API |
| [docs/I18n.md](docs/I18n.md) | 国际化：引擎与输入的语言、后台轮次与续流用什么语言、资源包、内置子代理多语言、测试 |
| 插件 README | [goal](../solon-ai-harness-goal/README.md) · [queue](../solon-ai-harness-queue/README.md) · [steer](../solon-ai-harness-steer/README.md) · [loop](../solon-ai-harness-loop/README.md) · [memory](../solon-ai-harness-memory/README.md)（每份都有命令用法、门面 API 与注意事项） |

### 怎么读这份文档

| 你想做什么 | 读哪里 |
|---|---|
| 先把引擎跑起来 | 第一章（1.1 依赖 → 1.2 构建 → 1.3 跑第一轮） |
| 让代理遵守项目约定（AGENTS.md） | §1.6 |
| 让新一轮带上往轮的工具过程（历史策略） | §1.7 |
| 搞清楚一份输入能装什么 | 第二章（input 的装配能力） |
| 接一个真产品（自己处理流、审批、停止） | 第三章（二段处理的完整示例） |
| 照着场景抄代码 | 第四章（CLI / Web SSE / IM / 同步问答 / 多模态 / 子代理 / 命令任务 / 排队 / 程序轮次 / 多租户） |
| 加命令 / 子代理 / 扩展 | 第五章、第六章、第八章 |
| 子代理对话的持久化、存储与清理 | §6.3 |
| 调权限与安全 | 第七章、第九章 |
| 输出英文或多语言 | §1.5（国际化） |
| 查结构 / 躲坑 | 第十章、第十一章 |

> **术语**：**input** 是一次 `handle` 的输入（`HarnessInput` / `InputOutcome` / `InputScope`）；**run** 是受理后开出的一条流
> （`runId` / `RunTicket` / `RunDispatch`）；**step** 是 ReAct 内部的一步推理加工具调用（`maxTurns` 沿用旧名，计的是 step）。
> 正文里的「一轮」、「本轮」指 run。

---

## 一、引擎

### 1.1 依赖

| 坐标 | 内容 | 适用 |
|---|---|---|
| `solon-ai-harness-core` | 引擎、输入、命令、权限、作用域、SPI | 只用引擎，或自己写插件 |
| `solon-ai-harness-goal` / `-queue` / `-steer` / `-loop` / `-memory` | 单个插件（各自只依赖 core） | 按需挑选插件 |
| `solon-ai-harness` | **聚合包**：只做引用（没有源码），一次引齐核心与全部插件 | 想要「一次引全」的应用 |

```xml
<dependency>
    <groupId>org.noear</groupId>
    <artifactId>solon-ai-harness-core</artifactId>
    <version>${solon-ai.version}</version>
</dependency>
```

> 聚合包**不自动装配**：插件上了类路径不会自己生效，需在构建期装配——逐个 `Builder.extensionAdd(...)`（见 §1.4）；运行期 `addExtensionIfAbsent` 只在 `runtimeMutable` 时可用（SERVER 下抛 `IllegalStateException`）。写插件的模块请依赖 `solon-ai-harness-core`，不要依赖聚合包。

### 1.2 构建引擎

```java
HarnessEngine engine = HarnessEngine.of("/data/work", ".solon/")   // 工作区, 引擎根目录
        .systemPrompt("你是一名 AI 编程助手")
        .sessionProvider((id, parentId, create) -> InMemoryAgentSession.of(id)) // 必填（生产环境应缓存实例，见本节下方「会话提供者」）
        .modelAdd(new ChatConfig().then(cfg -> {
            cfg.setName("deepseek");                               // 模型别名
            cfg.setApiUrl("https://api.deepseek.com");
            cfg.setApiKey(System.getenv("DEEPSEEK_API_KEY"));
            cfg.setModel("deepseek-chat");
            cfg.setContextLength(128_000);
            cfg.setConcurrency(5);                                 // 会话选用该模型时，后台子任务（task_start）的并发上限（§6.3）
        }))
        .defaultModel("deepseek")
        .toolsAdd(ToolName.TOOL_ALL_FULL)                           // 主代理工具权限（§7）
        .build();
```

> 缺省（`STANDALONE` 模式）下 `build()` 只硬校验 `sessionProvider`。没配模型（或 `defaultModel` 不在模型表里）时 `build()` 只打一条告警、不报错
> （允许构建后再 `addModel`），没补上的话**首次 `handle`** 时由 `ReActAgentConfig` 抛 `chatModel is required`。
> `deployMode(DeployMode.SERVER)` 会在构建期直接校验状态来源、模型、`defaultModel` 与 `scopeResolver`，不满足抛 `IllegalStateException`。

`of(workspace, harnessHome)` 与 `sessionProvider` 之外的全部 builder 方法：

| 分类 | 方法 | 默认值 | 说明 |
|---|---|---|---|
| 提示词 | `systemPrompt(String)` | `null` | 主代理系统提示词 |
| 提示词 | `projectRulesEnabled(Boolean)` | `true` | 给主代理与所有子代理注入工作区里的 `AGENTS.md`（§1.6）；与权限规则无关 |
| 提示词 | `projectRulesSourceAdd(ProjectRulesSource)` | — | 登记用户级 `AGENTS.md`（`ProjectRulesSource.ofUser`，排在项目各层之前）（§1.6） |
| 提示词 | `projectRulesMaxBytes(Integer)` | `65536` | 项目规范一次注入的总预算（UTF-8 字节，`<=0` 不限）（§1.6） |
| HTTP | `userAgent(String)` | `null` | 引擎级 User-Agent |
| HTTP | `httpProxy(host, port)` / `httpProxy(Proxy)` | 直连 | 引擎级代理；传 `null`（Proxy 形式）表示直连 |
| HTTP | `httpCustomizeAdd(Consumer<HttpUtils>)` | — | 每次 LLM 请求创建 `HttpUtils` 后执行，可覆盖/追加 proxy、header、timeout 等 |
| HTTP | `httpCustomizeSet(Consumer<HttpUtils>)` | — | 同上，但替换既有钩子 |
| 推理 | `maxTurns(Integer)` | `0` | 最大推理-行动轮次（0 不限；到上限时停用工具，让模型用文字总结收尾） |
| 历史 | `sessionWindowSize(Integer)` | `12` | 带最近 N 条历史消息（只对 `simple` 策略有效；`0` 表示所有策略都不带历史）。起点按块对齐以便命中提示词缓存，实际为 N 到 N + 块长 − 1 条（块长为 N 的一半，2 ~ 8；缺省 12 ~ 17 条） |
| 历史 | `historyPolicy(HistoryPolicy)` | `simple` | 引擎缺省的会话历史策略（§1.7） |
| 历史 | `compressionThreshold(maxContextRatio)` | `0.8` | 触发压缩的上下文占比（只按 Token 估算，不按消息条数；带消息条数的旧重载已弃用、条数不再生效） |
| 历史 | `compressionDefaultContextLength(Long)` | `128000` | 未知上下文长度时按此估算 |
| 历史 | `compressionConversationMode(Boolean)` | `false` | 引擎自建的压缩策略启用整段对话模式：摘要请求沿用推理请求前缀（系统提示、工具定义、原始消息）末尾追加指令，可复用提示词缓存（实测摘要请求命中约 0% → 66%）。**需先配好 `cacheControl`**（或模型级缓存控制）：收益全在缓存折价上，没配缓存时请求从一段文本变成整段对话加工具定义、全额付费且更容易被截断。只对引擎自建的拦截器生效，构建后不可改 |
| 历史 | `compressionInterceptor(...)` | 引擎自建 | 替换上下文压缩拦截器；不配时构造期用上述阈值自建 `ContextCompressionInterceptor`：单一 `HierarchicalCompressionStrategy` 滚动摘要（摘要上限 2500 Token），压缩后总量目标为阈值 × `tokenTargetRatio`（默认 `0.3`），单条消息自动上限封顶 32K Token；要组合策略或改这些参数时自行装配 |
| 历史 | `cacheControl(CacheControl)` | `null` | 提示词缓存控制（如 Anthropic 式缓存）。引擎级设置只在模型没配时补位（模型级优先，不会覆盖模型已配的缓存键）；本轮请求选项最优先 |
| 沙箱 | `sandboxEnabled(Boolean)` | `true` | 文件系统沙箱 |
| 沙箱 | `sandboxAllowUserHome(Boolean)` | `false` | 允许访问用户主目录 |
| 沙箱 | `sandboxSystemRestrict(Boolean)` | `true` | 禁止访问系统路径 |
| 权限 | `toolsAdd(...)` / `disallowedToolsAdd(...)` | 空 | 主代理工具权限（§7） |
| 权限 | `permissionRuleAdd(PermissionRule)` | 空 | 权限规则 |
| 权限 | `hitlEnabled(Boolean)` | `false` | HITL 拦截总开关（三条件之一，§9.2） |
| 权限 | `hitlInterceptor(HITLInterceptor)` | 引擎自建 | 不配时构造期自建，默认只绑 `BashToolStrategy` 到 `bash` 与 `bash_start` |
| 子代理 | `taskEnabled(Boolean)` | `true` | 子代理任务总开关；关闭后不提供 `task` / `task_start` / `task_wait` / `task_stop`。框架层是合法开关，是否允许关掉由宿主决定（§6.3） |
| 子代理 | `taskAsyncEnabled(Boolean)` | `true` | 后台子代理任务（`task_start` / `task_wait` / `task_stop`）；关闭后只留同步的 `task`，委派策略换成逐个委派（§6.3） |
| 子代理 | `taskDefaultConcurrency(Integer)` | `5` | 子代理默认并发上限（`1~10`，`0`=未设置取默认 5；会话模型配了 `AiConfig#concurrency` 以模型为准；只对后台任务生效，§6.3） |
| 子代理 | `subagentEnabled` / `subagentDefaultConcurrency` | — | **已弃用**（4.3.0）：改用 `taskEnabled` / `taskDefaultConcurrency` |
| 子代理 | `taskCrossRound(boolean)` | `true` | 后台任务（`task_start`）能否活过父代理本轮；`false` = 本轮结束即取消（§6.3「后台任务的生命周期」） |
| 子代理 | `taskCompletionDelivery(TaskCompletionDelivery)` | `WAKEUP` | 后台任务完成后：`WAKEUP` 会话空闲时开一轮通知；`QUIET` 不开轮，留到下一次推理前送达 |
| 子代理 | `taskMaxConsecutiveWakes(int)` | `0`（不限） | 连续由任务通知开轮的上限，用户输入后清零；运行期用 `engine.setTaskMaxConsecutiveWakes(n)` 调整（§6.3） |
| 子代理 | `disallowedAgentsAdd(String... / Collection)` | 空 | 按名字禁用子代理（内置的、自定义的都适用；SERVER 下只能这样或在 `onAttach` 里改，§6.1） |
| 工具 | `bashAsyncEnabled(Boolean)` | `false` | Bash 异步执行 |
| 重试 | `apiRetries` / `mcpRetries` / `modelRetries` | 各 `3` | OpenAPI / MCP / 模型调用重试次数 |
| 资源 | `modelAdd(ChatConfig)` / `defaultModel(String)` | 空 | 模型与默认模型 |
| 资源 | `extensionAdd(HarnessExtension)` | 空 | 扩展（§1.4 的插件也从这里装，§8；长期记忆是插件 `MemoryExtension`，§1.6.1） |
| 资源 | `mountAdd(Mount)` | — | 挂载（`@harness-agents` 内置挂载不可替换，会抛 `IllegalArgumentException`） |
| 资源 | `mcpServerAdd(name, params)` | 空 | MCP 服务器 |
| 资源 | `apiServerAdd(ApiSource)` | 空 | OpenAPI 来源（键为 `getDocUrl()`） |
| 命令 | `commandAdd(Command)` / `commandLoad(source, dir)` | 空 | 构建期注册命令（SERVER 下只能这样，§5.1） |
| 前缀 | `commandPrefix(String)` | `"/"` | 命令前缀，支持多字符（§5.5） |
| 前缀 | `agentPrefix(String)` | `"@"` | 子代理提及前缀，支持多字符（§5.5） |
| 刹车 | `stopLoopInterceptor(StopLoopInterceptor)` | `StopLoopInterceptor(3, 8).excludeTools("task_wait", "bash_wait")` | 重复调用刹车；不配时构造期自建，并排除两个合法的长轮询工具（同参反复等待不算死循环）。自定义的拦截器不替你排除，需要时自己调 `excludeTools(...)` |
| 受理 | `admissionTimeoutMs(Long)` | `60000` | `handle` 返回 `TASK` 后占位的时限（§3.6） |
| 程序轮 | `programDispatchTimeoutMs(long)` | `30000` | 程序收件箱交给派发器后，等待其调 `handle` 的时限；超时退回队首，旧票据作废（§4.9） |
| 程序轮 | `programSweepIntervalMs(long)` | `2000` | 收件箱巡检周期（处理派发超时、延时重派）；`0` = 关闭巡检，仅测试用 |
| 程序轮 | `programMaxQueuedPerSession(int)` | `32` | 每个会话最多排队的程序条目，超出的投递以 `DROPPED(overflow)` 结束并记 WARN |
| 程序轮 | `programHeadlessMaxThreads(int)` | `64` | 程序派发与无头执行共用的工作线程上限（按需创建，空闲 30 秒回收） |
| 存储 | `stateSource(MountSource)` | `<workspace>/<harnessHome>` 本地目录 | harness 状态来源（会话级状态、goal 索引、loop 任务等），模型不可见 |
| 语言 | `locale(Locale)` | `null`（全局默认语言，中文） | 引擎实例的默认语言：输入没带语言时用它；goal 后台轮次先用目标创建时记下的语言，没有才用它；loop 后台轮次总是用它（§1.5） |
| 服务端 | `deployMode(DeployMode)` | `STANDALONE` | 部署模式（本机单用户 / 多租户服务端）；`SERVER` 的缺省见本表「服务端为」各项，完整对照见 [SAAS.md](docs/SAAS.md) §2.1 |
| 服务端 | `scopeResolver(InputScopeResolver)` / `scopeRequired(boolean)` | `null` / `false`（SERVER 为 `true`） | 输入级作用域（只能收窄的强制边界）；解析器在归属检查之后、会话锁之外调用 |
| 服务端 | `sessionOwnership(SessionOwnership)` | `SessionOwnership.LOCAL` | 多节点单写者租约；引擎池里共用同一个实现时用 `SessionOwnership.namespaced(tenantId, delegate)` |
| 服务端 | `cwdPolicy(Predicate<String>)` | 不校验 | 会话工作目录的边界策略：`setSessionCwd` 与终端工具使用端都按真实路径校验，不满足抛 `SecurityException` |
| 服务端 | `runtimeMutable(boolean)` | `true`（SERVER 为 `false`） | 运行期是否允许改引擎级全局配置；为 `false` 时命令与子代理注册表（含子代理禁用名单）在 `build()` 末尾封口 |
| 资源 | `taskExecutor(ExecutorService)` | 引擎私有，上限 64 线程 | 子代理执行器（引擎池可共用一个有界池）；宿主注入的共享执行器由宿主关闭，引擎 `shutdown` 不动它 |
| 服务端 | `sandboxSelfBootstrap(boolean)` | `true`（SERVER 为 `false`） | 是否由引擎自行初始化进程级 OS 沙盒 |
| 服务端 | `protectedStatePaths(List<String>)` | `sessions, memory, channels, tasks.json, loop, goal` | 相对 harnessHome，模型文件工具与 bash 都不得读写 |

> 三个拦截器位（压缩 / 刹车 / HITL）不配时都会在**构造期自建默认实现**，自建时机早于 `build()` 末尾的 `extension.onAttach(engine)`——所以扩展在 `onAttach` 里通过 `engine.getCompressionInterceptor()` 等拿到的必是最终实例。

**会话提供者**（`AgentSessionProvider#getSession(sessionId, parentSessionId, createIfAbsent)`，唯一方法）：`createIfAbsent=false` 且会话不存在时必须返回 null 且无副作用（不建实例、不写存储、不放缓存）。`parentSessionId` 为 null 表示顶层会话；非 null 表示子会话（子代理任务），可据此存在父会话之下、删父会话时连带删除，不关心就忽略。子代理对话的持久化也由它决定（下面的内存写法重启即丢，落盘写法见 §6.3「子代理对话的持久化」）。生产实现应缓存实例：

```java
Map<String, AgentSession> map = new ConcurrentHashMap<>();
AgentSessionProvider provider = (id, parentId, create) -> create
        ? map.computeIfAbsent(id, InMemoryAgentSession::of)
        : map.get(id);
```

### 1.3 跑第一轮

最简形态：一份 `HarnessInput` + 一次 `handle` + 订阅装配好的请求（两段式的全部内容见第三章）。

```java
AgentSession session = engine.getSession("demo");               // 不存在则新建（取会话口径见下表）

InputOutcome outcome = engine.handle(HarnessInput.of(session, "看下当前项目结构"));
if (outcome.getKind() == InputOutcome.Kind.TASK) {
    outcome.getRequest().stream().blockLast();                  // 事件流；订阅时机由你定
}

// 一次性拿最终文本（只适合短任务：它同样只转发 getRequest().call()）
String answer = engine.handle(HarnessInput.of(session, "总结一下这个仓库"))
        .call()
        .getContent();
```

取会话的几个方法别混用：

| 方法 | 语义 |
|---|---|
| `engine.getSession(id)` | 不存在就**新建**（终端、一次性场景） |
| `engine.getSessionOrNull(id)` | 只取不建，不存在返回 null（管理接口、只读查询） |
| `engine.requireSession(id)` | 不存在抛 `IllegalArgumentException`（外部传入的 ID 先校验） |
| `engine.getSession(id, createIfAbsent)` | 顶层会话，按参数决定建不建 |
| `engine.getSession(id, parentId, createIfAbsent)` | 子会话（子代理任务）：带父会话 ID 交给提供者，可存在父会话之下（§6.3） |

### 1.4 装配会话插件

goal / queue / steer / loop 四个插件**跨轮维护会话级状态**，命令只改状态、只声明意图，执行与投递要有人接线。装配一律在**构建期**用 `Builder.extensionAdd` 完成（STANDALONE / SERVER 通用，SERVER 下 build 之后不能再挂扩展）；不要哪个删哪一行，自己的扩展也是同一写法：

```java
HarnessEngine engine = HarnessEngine.of(ws, ".solon/").stateSource(stateSrc) /* ... */
        .extensionAdd(QueueExtension.builder().maxSize(20).build())       // 会话忙时排队
        .extensionAdd(new SteerExtension())                               // 运行中插话
        .extensionAdd(GoalExtension.builder().roundConcurrency(2).build()) // 按需
        .extensionAdd(LoopExtension.builder().store("loop").quota(sid -> 20).build())  // 按需；挂接时取引擎状态来源
        .extensionAdd(MemoryExtension.builder().workspaceSource(memorySrc).build())     // 按需；长期记忆（§1.6.1）
        .build();
```

插件自带的命令（`/goal`、`/queue`、`/steer`、`/loop`、`/memory`）在 `onAttach` 时注册；`/queue`、`/steer` 忙时旁路执行，`/goal`、`/loop` 忙时进积压或被拒绝。运行期 `engine.addExtensionIfAbsent(...)` 只在 `runtimeMutable` 时可用（STANDALONE 缺省；SERVER 下抛 `IllegalStateException`）。

装配之后，核心里能读到的公共事实（宿主配置面板常用的那几项）：

```java
SessionStatus st = engine.status(session);        // 运行流 / HITL / 受理窗口 / 取消代数 + 各插件贡献的键
boolean idle     = engine.isIdle(session);        // 不占用、无积压，且程序收件箱没有待派发 / 进行中的条目
boolean occupied = st.isOccupied();               // 不该开新回合（含 HITL 挂起、受理占位）
```

插件协作契约（`spi.InputBacklog`、`spi.RunDispatch`、各状态键）见 [ENGINE-L1](docs/ENGINE-L1.md) 第三章。

### 1.5 国际化（语言）

给模型和用户的文案（协议指令、工具返回文案、命令回执、HITL 理由、取消消息、内置子代理等）内置中文和英文。不配置时为中文，与 4.1 逐字一致。

```java
// 引擎实例的默认语言：一个引擎只服务一种界面语言时，配这里就够了
HarnessEngine engine = HarnessEngine.of(ws, ".solon/")
        .locale(Locale.ENGLISH)
        /* ... */
        .build();

// 单次输入指定语言（优先于引擎）：同一引擎服务多种语言时，每次输入带上用户的语言
engine.handle(HarnessInput.of(session, "list the files").locale(Locale.ENGLISH));

// 全局默认语言（智能体、harness、talent 共用）
AiI18n.setDefaultLocale(Locale.ENGLISH);
```

语言怎么定：

| 场景 | 用哪个语言 |
|---|---|
| 一次输入 | `HarnessInput.locale` > 引擎 `locale` > `AiI18n` 全局默认（`engine.localeOf(input)`），受理时定一次，下传到这一轮的整条链路，不回写输入 |
| 续流（`decide`、`resume(true)`、`/continue`） | 沿用原来那一轮的语言（会话重新加载后也一样）；续流输入显式带了语言时以输入为准 |
| goal / loop 后台轮次、插件门面 | 引擎实例的语言 `engine.getLocale()` |
| 命令 | `input.getLocale()`（即本次输入的生效语言），`description(Locale)` / `examples(Locale)` 按它输出 |
| 自己要按会话出文案 | `engine.localeOf(session)`；取消回执用 `InterruptPlan.cancelText(session)`（当前文案：`已停止。`；它只给界面与渠道看，带 `_interrupted` 标记，加载历史时不交给模型，改为补一条 `[Request interrupted by user]`） |

> 才能（Talent）不保存语言，需要时从请求里取：指令用 `prompt.locale()`，工具返回文案用工具方法末尾的 `String __locale` 参数（框架注入，不进 schema；直接调用工具方法时传 `null` 表示默认语言）。
> 工具描述与参数说明只给模型看，不做国际化。

资源包位置、扩展新语言（如加 `_ja.yml`）、覆盖文案、内置子代理多语言与测试，见 [docs/I18n.md](docs/I18n.md)。

### 1.6 项目规范（AGENTS.md）

引擎缺省给主代理和**所有子代理**注入工作区里的 `AGENTS.md`（`ProjectRulesTalent`，`engine.getProjectRulesTalent()` 可取）。整体关闭用 `Builder.projectRulesEnabled(false)`，代理定义里没有单独的开关。

引擎自己只读项目各层；用户级规范（所有工作区都生效）的位置因产品而异，由宿主用 `ProjectRulesSource.ofUser` 登记，之后与项目各层同样送达（4.3.0 起，此前需宿主自行并入 `systemPrompt`，只进主代理）。不支持项目内工具专属目录里的规范（如 `.solon/AGENTS.md`）：同行（opencode / pi / deepseek-harness）都没有这种位置，它与根目录 `AGENTS.md` 作用重复。引擎不提供生成 `AGENTS.md` 的命令：它应由人维护、在使用中积累，只写仓库里看不出来的内容（确切的构建与单测命令、不合常规的约定、容易踩的坑），不写项目概览；需要时可自行放一个 Markdown 自定义命令。

```java
HarnessEngine engine = HarnessEngine.of(ws, ".solon/")
        .projectRulesEnabled(true)     // 缺省即开启；不想要时传 false
        // 用户级：排在项目各层之前
        .projectRulesSourceAdd(ProjectRulesSource.ofUser("~/.solon/AGENTS.md", FileMountSource.of(userHome.resolve(".solon")), "AGENTS.md"))
        .projectRulesMaxBytes(64 * 1024) // 一次注入的总预算（缺省即 64KB）
        /* ... */
        .build();
```

| 规则 | 说明 |
|---|---|
| 文件 | 只认 `AGENTS.md`（不读 `CLAUDE.md`，那不是本约定） |
| 范围 | 从本轮工作目录（`__cwd`）往上到工作区根，每层一份、由近及远；工作目录在工作区外时只读工作区根，不读工作区之外的文件 |
| 顺序 | 用户级（`ofUser`）→ 工作目录由近及远到工作区根；同一个文件经不同来源到达只收一次 |
| 读取 | 经工作区来源（`getWorkspaceSource()`，可以是本地目录，也可以是数据库等实现）；按 UTF-8 读，单个文件最多 512KB；一次注入（系统提示词里的一整段、子目录按需加载的一批）按注入顺序分配总预算（`projectRulesMaxBytes`，缺省 64KB），超出部分截断并提示模型用 `read` 读原文 |
| 时机 | 每次运行开始时现读，写进系统提示词；运行中途文件改了，下一次推理前追加一条变更消息（不再适用 / 新增 / 有变化的整段原文）；文件大小、修改时间没变且不是刚改过的，只 stat 不重读内容 |
| 子目录 | `read` / `ls` 成功后，从目标所在目录往上找到工作目录为止（不含），把途经的 `AGENTS.md` 以消息注入本次运行；按工作记忆里的注入记录去重，压缩后看不到了、再读到时会重新注入 |
| 容错 | 读取出错时沿用上次读到的内容（条目确实不存在才去掉）；同一个文件经软链接别名到达只收一次；工作目录是否在工作区内按真实路径判断（与 `cwdPolicy` 一致） |

- **为什么是才能**：才能指令追加在系统提示词的角色段之后，子代理定义正文、引擎 `systemPrompt`、`HarnessInput.systemPrompt` 任一整段替换角色段都不会把它丢掉；它挂在所有才能最前面（内容稳定，利于提示词缓存）。
- **只管项目各层这一通用约定**：用户级规范（如 `~/.xxx/AGENTS.md`）、工具专属目录里的规范、配置里的 instructions 等位置因产品而异，框架不读，由宿主自行读取后并入 `systemPrompt`。
- 这里的「规范」指项目说明（Project rules），与权限规则（`permissionRuleAdd`）无关，关闭它不影响权限判定。

### 1.6.1 长期记忆（插件）

长期记忆是独立插件 `solon-ai-harness-memory`（文件型记忆，参照 ZCode）：每条记忆一个 md 文件加一份由模型维护的 `MEMORY.md` 索引，没有专用工具，模型用通用文件工具读写隐藏挂载 `@workspace-memory` / `@user-memory`；只挂主代理；可选每轮结束后的后台提取；自带 `/memory` 整理命令。来源是任意 `MountSource`（本地目录或数据库等）。

```java
HarnessEngine.of(workspace, ".soloncode/")
        .extensionAdd(MemoryExtension.builder()
                .workspaceSource(FileMountSource.of(Paths.get(workspace, ".soloncode/memory")))   // @workspace-memory
                .userSource(FileMountSource.of(Paths.get(userHome, ".soloncode/memory")))       // @user-memory
                .build())
        .build();
```

用法、加载与对账规则、后台提取、管理面板接法与旧数据迁移见 [memory README](../solon-ai-harness-memory/README.md)。

### 1.7 会话历史策略

缺省（`simple`）新一轮只带往轮的「用户消息 + 最终答复」，与之前的版本逐字节一致。历史策略可以让新一轮带上往轮的工具过程：`digest`（结论后附工具记录）、`tiered`（最近几轮完整、较早摘要、更早只留结论，编码场景推荐）、`full`（完整回放）。策略本身、参数、记录与回放规则在 solon-ai-agent（[README](../solon-ai-agent/READMD.md) 第六章，逐项说明见 [HistoryMode.md](../solon-ai-agent/docs/HistoryMode.md)），这里只讲引擎怎么配。

```java
// 引擎缺省
HarnessEngine engine = HarnessEngine.of(ws, ".solon/")
        .historyPolicy(HistoryPolicies.tiered().fullRuns(3).digestRuns(10))
        /* ... */
        .build();

engine.setHistoryPolicy(HistoryPolicies.digest());                 // 运行期改缺省：下一条新消息生效，不重建代理

// 宿主把「用户选了哪种模式」存进配置时只存名字，启动或保存时还原成策略
HistoryMode mode = HistoryMode.of(settings.getHistoryMode());       // 空或无法识别时为 SIMPLE（不返回 null）
engine.setHistoryPolicy(HistoryPolicies.of(mode));

// 单轮覆盖：在装配好的请求上再写 options（累加语义，后写覆盖）
InputOutcome outcome = engine.handle(HarnessInput.of(session, "跑一下健康检查"));
if (outcome.getKind() == InputOutcome.Kind.TASK) {
    outcome.getRequest().options(o -> o.historyPolicy(HistoryPolicies.simple()));
}
```

| 规则 | 说明 |
|---|---|
| 优先级 | 单轮覆盖（请求上的 options）> 扩展在 `onRequestAssemble` 里写的值 > 引擎缺省 |
| 没有会话级选择 | 记录多少由每一轮当时生效的策略决定，会话中途切到更高的模式，之前的轮次也回放不了过程，效果不直观，故框架只给引擎级配置。确实要按会话或按轮次区分时，用上面两个覆盖入口自行实现 |
| 生效范围 | 只对新消息；续流（HITL 审批、`resume(true)`、`/continue`）不加载历史。主代理与顶层选中的子代理都按上面的优先级；`task` / `task_start` 委派的子代理保持 `simple`，要改在 `onRequestAssemble(isDelegated=true)` 里写 |
| 存储 | 完整的工具过程存在会话的旁路日志里（`AgentSession#getRunJournal()`），不进主消息流。`InMemoryAgentSession` / `FileAgentSession` / `RedisAgentSession` 内置支持；会话提供者返回的自定义会话不支持时，`tiered` / `full` 只能记到工具记录 |
| 分叉与删除 | 宿主分叉会话时，在复制主消息流之后调 `FileAgentSession.copyRunJournal(...)`；会话的 `clear()` 连带清空旁路日志。回退不用处理：被删掉的轮次留下的日志会被忽略 |
| 预算 | 与上下文压缩同口径：按引擎的压缩拦截器（`compressionThreshold` 的比例、`compressionDefaultContextLength`）算压缩阈值，历史最多占它的 `maxTokensPercent`% |
| 没有内置命令 | 历史策略属于配置，放配置文件或设置页，引擎只提供 `historyPolicy` / `get/setHistoryPolicy` |
| 与其它配置的关系 | `sessionWindowSize` 只在 `simple` 下按消息条数截取；其它模式下只当开关（0 = 不带历史），回放多少由策略参数与预算决定。`compressionThreshold` 的比例既决定本轮工作记忆何时压缩，也决定历史预算 |

> `tiered` / `full` 会增加每轮的 token，并把工具输出持久化到会话存储里。多租户服务端请评估数据留存要求后再开启。

### 1.8 运行时目录

```
{harnessHome}/          # 默认 .solon/
├── sessions/           # 会话快照
├── skills/             # 技能（SKILL.md）
├── agents/             # 子代理定义（*.md）
├── commands/           # Markdown 自定义命令
├── memory/             # 旧版记忆目录（4.3.0 起记忆来源由宿主经 MemoryExtension 的 workspaceSource / userSource 指定）
└── channels/           # IM 通道配置
```

派生方法（引擎上直接读取）：`getHarnessHome()` / `getHarnessSessionsDir()` / `getHarnessSkillsDir()` / `getHarnessAgentsDir()` / `getHarnessCommandsDir()` / `getHarnessMemoryDir()` / `getHarnessChannelsDir()`；这些返回的都是目录名，清单看 `getSkills()` / `getAgents()`。工作区与状态来源是 `getWorkspace()` / `getWorkspaceSource()` / `getStateSource()`。

> 上面是缺省布局。配了 `stateSource(...)` 后，harness 自己的状态（会话级状态、`goal/active/` 索引、`loop/` 任务）落在该来源里；
> 会话快照的存放位置由 `sessionProvider` 决定。`protectedStatePaths`（缺省 `sessions, memory, channels, tasks.json, loop, goal`，
> 相对 harnessHome）对模型的文件工具与 bash 不可读写。

### 1.9 生命周期

```java
engine.addMcpServer("slack", mcpServerParams);       // 运行期加资源
engine.addApiServer(apiSource);
engine.addMount(Mount.builder().alias("@project-agents").type(MountType.AGENTS)
        .source(FileMountSource.of(Paths.get("project-agents"))).build());

// addMount / removeMount 在构建期扩展挂接时（onAttach）总是可以调用（如记忆扩展挂 @workspace-memory）；
// 构建完成后受 runtimeMutable 约束

engine.shutdown();     // 幂等：遍历回调每个扩展的 onDetach + 关闭 MCP 连接 / 子代理执行器
```

`shutdown()` 之后的 `handle` 返回 `REJECTED(engine_closed)`（`isClosed()` 为 true），据此可以判断手里的引擎引用是否还有效。

---

## 二、input 的装配能力（`HarnessInput`）

一次 `handle` 的全部输入上下文都在 `HarnessInput` 里：会话与正文、选择项、附件、渠道特性、作用域、审批与续流、宿主域属性。**引擎只装配，不落盘、不解析线上协议**——拿不准的字符串转枚举、文件先存到工作区，都由调用方在交给引擎之前完成。

### 2.1 全景

```java
HarnessInput input = HarnessInput.of(session, "帮我看看这个 @explore")   // 会话 + 原始正文
        .systemPrompt(null)                     // 本轮整体替换系统提示词（null = 沿用智能体配置）
        .selectedModel("deepseek")              // 显式模型（> 会话级 > 默认模型）
        .selectedAgent("explore")               // 选择器兜底（正文里的 @提及优先）
        .selectedSkill("@user-skills/chart-image")   // 本轮技能视野
        .selectedMcp("mysql")                   // 本轮 MCP 视野
        .attachments(atts)                      // 多媒体块 + 文件引用
        .origin(InputOrigin.of("web", "u1", "s1", null))   // 渠道来源身份
        .locale(Locale.CHINESE)                 // 本轮语言
        .principal("u1")                        // 提交者主体（与会话主体校验）
        .attr("reasoningEffort", "low")          // 宿主域属性（引擎不解读，进积压原样保存）
        .terminal(true)                          // 本渠道是否具备终端能力
        .trimContent(true);                      // 剥提及后去空白

InputOutcome outcome = engine.handle(input);
```

| 分类 | 方法 | 说明 |
|---|---|---|
| 普通输入正文 | `of(session, text)` / `of(text)` | 明确表示非程序输入；宿主不带会话时由外层用 `copyFor` 绑定。`engine.handle(session, text)` 可直接受理短文本 |
| 提示词 | `systemPrompt(String)` | 整体替换目标智能体的系统提示词；为空沿用配置 |
| 选择 | `selectedModel(String)` | 显式模型，优先于会话级选择，再回退默认模型 |
| 选择 | `selectedAgent(String)` | 选择器兜底子代理；HITL 决策与续流路径上优先级最高 |
| 选择 | `selectedSkill(String...)` | 本轮技能视野：收窄清单 + 预加载选中技能正文 |
| 选择 | `selectedMcp(String...)` | 本轮 MCP 服务视野（按 `addMcpServer` 的配置名匹配） |
| 选择 | `explicitAgent(String)` | 请求体显式指定，**优先级最高**（面板/桌面端用） |
| 附件 | `attachments(InputAttachments)` / `media(MediaBlock)` / `reference(path)` | 多模态块与文件引用 |
| 渠道 | `origin(InputOrigin)` | 渠道 / 发送者 / 返回地址 / 入站关联键 |
| 渠道 | `terminal(boolean)` | 本渠道是否有终端交互能力（默认 false） |
| 渠道 | `commandAware(boolean)` / `agentAware(boolean)` | 是否识别 `/命令` / `@提及`（默认 true） |
| 渠道 | `commandOutputFactory(CommandOutputFactory)` | 命令回执怎么落地（默认缓冲式，§5.4） |
| 边界 | `scope(InputScope)` | 本轮强制边界（只能收窄，§2.6） |
| 边界 | `principal(String)` | 提交者主体；非空时必须与会话主体一致 |
| 忙态 | `whenBusy(BusyPolicy)` | 会话忙时：进积压 / 先插话 / 直接拒绝（§2.7） |
| 审批 | `hitl(action, callId)` + `hitlOutput(text)` + `resume(true)` | 写决策 + 尝试续流（§2.8） |
| 续流 | `resume(boolean)` | 不产生新输入，按挂起的 `tool_calls` 续跑 |
| 其他 | `locale(Locale)` / `attr(k, v)` / `attrs(Map)` / `agentNameValidator(Predicate)` / `trimContent(boolean)` | 语言、宿主域属性、子代理名校验、剥提及后去空白 |
| 派生 | `derive(text)` | 用「本轮的全部属性 + 新正文」派生一份新输入（命令产物走它） |
| 框架内 | `ofProgram(session, text, channel)` / `copyFor(session)` / `restoredScope` / `resolvedScope` | 程序轮次、受理与积压内部使用，业务代码不要调 |

### 2.2 选择项：模型 / 子代理 / 技能 / MCP

四者的回退口径一致而清晰：

| 选择项 | 本次输入 | 会话级 | 智能体声明 | 兜底 |
|---|---|---|---|---|
| 模型 | `selectedModel` | `engine.setSessionModel` | 代理定义里的 `model` | `defaultModel` |
| 子代理（顶层） | `explicitAgent` > 正文 `@提及` > `selectedAgent` | `engine.setSessionAgent` | — | 主代理 |
| 技能视野 | `selectedSkill` | `engine.setSessionSkills` | 定义里的 `skills` | 不限制（全量目录） |
| MCP 视野 | `selectedMcp` | `engine.setSessionMcps` | 定义里的 `mcpServers` | 不限制（全部已注册服务） |

会话级选择随快照持久化，之后该会话每一个新轮次自动回退到它——用户消息、IM、后台任务完成后唤醒的一轮、goal、loop、队列续发都一样（历史模式没有会话级选择，见 §1.7）：

```java
engine.setSessionModel(session, "gpt-4o");
engine.setSessionAgent(session, null);                                  // null = 清掉选择
engine.setSessionSkills(session, Arrays.asList("@user-skills/office"));  // 失效名会被剔除，全失效按「不限制」
```

子代理选择的几点补充：

- 宿主本次传了 `explicitAgent` / `selectedAgent` 就不回退；**空串表示本次明确用主代理**（「每条消息显式」的宿主对主代理传 `""`，排队续发时同样生效）；选择已失效时按主代理；
- 续跑不看会话级选择：审批续跑、`/continue`、`TraceUtil` 找执行轨迹用的是「上一轮实际执行的代理」（`SessionSelections.effectiveAgentOf`，引擎自动记录并随快照持久化）——轨迹按代理名分键，挂起期间用户可能已换了选择；
- 队列续发的消息带的是入队时的代理，只管它自己那一轮；程序轮也不是用户的选择。宿主不要用它们改写会话级选择。

**技能 / MCP 视野是「收窄」（技能可选预加载），不是权限边界**：

- 传空数组等价于不传（避免误把全部资源关掉）；传错名字只是「匹配不到」，不抛异常；
- 技能标识支持 `aliasPath` / `@aliasPath` / 唯一短名三种写法；
- `skill` 工具不受视野限制（被选技能的 SKILL.md 里引用另一个技能时不能断链）；
- 真要硬隔离用 `scope`（§2.6），名单外的项按「不存在」处理。

### 2.3 附件：多媒体与文件引用

两条通道，语义不同：

```java
InputAttachments atts = InputAttachments.of()
        .media(ImageBlock.ofBase64(base64, "image/png").filePath(".uploads/shot.png")) // 进消息内容（多模态块）
        .media(ImageBlock.ofUrl("https://cdn.example.com/x.png", "image/png"))
        .reference(".uploads/report.pdf");                                            // 只拼 [附件: path] 前缀，由代理自己读
```

- `media(...)`：块直接进入消息内容；block 上带 `filePath(...)` 时，模型看到的是一份已落盘的相对路径。
- `reference(path)`：不进消息体，只在正文前拼 `[附件: x]`，让代理用文件工具按需读取（大文件、PDF 之类）。
- **引擎不落盘**：由调用方保存到工作区（约定根 `.files/uploads`），再把结果交过来。
- 有附件时**不识别命令**（避免 `/path/to/x.png` 被误判），带附件的 `/cmd` 按普通消息处理、附件照常装配。

### 2.4 渠道特性：`origin` / `terminal` / 三个开关

```java
HarnessInput.of(session, text)
        .origin(InputOrigin.of("dingtalk", "u1", "chat42", "msg7"))  // 渠道 / 发送者 / 回复目标 / 入站消息键
        .terminal(true)                                              // 只有命令行宿主才开
        .commandAware(false)                                         // 文本不是用户手输时
        .agentAware(false);                                          // 文本由程序生成时
```

- `origin`：命令回执的路由依据，也会作为 `source` 元数据进 Prompt。`InputOrigin.NONE` 表示没有来源身份。
- `terminal(true)`：同时决定两件事——`terminalOnly()` 的命令是否放行、`CommandInput.isTerminal()` 的返回值。默认 `false`，CLI 必须显式打开，否则 `/help` 会裁掉 `terminalOnly` 命令、`/exit` 会被统一拦截。桌面端虽在本地运行也保持默认（它没有命令行终端）。
- `commandAware(false)`：定时任务提示词、排队的输入、命令内部自造的提示词都用它——这些即使以 `/` 开头也不该执行。
- `agentAware(false)`：goal 的 objective 之类程序文本用它——即使以 `@xxx` 开头也原样交给代理。

### 2.5 提前解析提及（`parseMention`）

需要在交给引擎前改写正文时（名字格式校验、规划模式加前缀、Goal 拦截等），不要自己拼 `AgentMentions.Options`——那会让同一段输入被解析两次且口径可能不同。用 `HarnessInput#parseMention`，它与 `handle` 内部走同一个入口：

```java
AgentMentions.Mention mention = HarnessInput.of(session, raw)
        .explicitAgent(requestedAgent)        // 可空
        .agentNameValidator(name -> ...)      // 可空
        .trimContent(true)
        .parseMention(engine);

String text  = mention.getText();        // 剥离提及后的正文，可安全用于改写
String agent = mention.getAgentName();   // 无有效提及时为 null

engine.handle(HarnessInput.of(session, text).explicitAgent(agent).trimContent(true));  // 二次解析幂等
```

提及识别的细节（两条路径行为不同，容易踩坑）：

- 必须有空白边界（`@bash 内容` 有效，`@bash内容` 无效）；
- **提及路径**剥掉 `@名字` 后只跳过一个字符，`@bash    x` 剩下 `  x`；
- **显式路径**（`explicitAgent`）走 `stripMention`，会吃掉其后所有空白，`@bash    x` 剩下 `x`；
- 名字不存在时不剥离，整段交给主代理自己判断；
- 需要两者一致时加 `.trimContent(true)`。

### 2.6 作用域（`scope`）：只能收窄的强制边界

```java
InputScope scope = InputScope.builder("tenant-a:u1")   // 主体标识（审计 / 配额 / 日志）
        .tools("read", "grep", "bash")     // 工具名单（逻辑名，可写 pi / * / **）
        .skills("@user-skills/office")     // 技能名单（与视野取交集）
        .mcps("mysql")                     // MCP 服务名单
        .commands("help", "model")         // 命令名单（可选）
        .build();

engine.handle(HarnessInput.of(session, text).scope(scope));
```

- 作用域由常驻的 `ScopeGuardInterceptor` 执行，优先级最高：越界调用在**执行前**就被填上拒绝结果，HITL 也不会为它弹卡。
- 显式 `scope(...)` 优先于引擎级 `scopeResolver`；`scopeRequired(true)` 且解析不到 → `REJECTED(scope_unavailable)`。
- 会话忙、输入要进积压时，只有**名单类维度**能保存（续发时与最新解析结果取交集，只会变窄）；带 `chatModel` / `attr` 的显式作用域会被拒绝（`scope_not_deferrable`），不会悄悄丢掉这些维度。
- 多租户请用引擎级 `scopeResolver(InputScopeResolver.byPrincipal(...))`，不要只靠每次输入显式传。

### 2.7 忙态策略（`whenBusy`）

会话忙（有运行流 / 正在受理另一条输入 / 积压里还有待执行输入）时怎么处理这条输入：

| 值 | 行为 | 适用 |
|---|---|---|
| `QUEUE`（缺省） | 进积压，当前一轮结束后由调用方续发；没装 queue 插件则按 `BUSY` 拒绝 | 推送型、聊天窗口 |
| `STEER` | 先作为插话交给正在运行的那一轮，插不进再排队 | 边跑边补充的输入框（需在受理前自己尝试 steer，直接走 `handle` 时按 `QUEUE` 处理） |
| `REJECT` | 直接 `REJECTED(busy)`，不进积压 | 一问一答（请求结束就没人接续发了） |

忙时可执行的命令（`runnableWhenBusy`，如 `/interrupt`、`/steer`）、审批决策、程序派发线程上的一轮不受影响。判定在会话锁内完成，不存在「先判空闲再被抢先」的窗口。

### 2.8 审批与续流（`hitl` / `resume`）

```java
// 审批：写决策 + 尝试续流，一次调用（HITLAction.of 由调用方解析线上字符串，脏值显式报错）
InputOutcome o = engine.handle(HarnessInput.of(session, null)      // 审批通常不带文本
        .hitl(HITLAction.of(action), callUuid)
        .hitlOutput(note)                                          // 可选：改写工具返回值
        .resume(true));

// 单纯续流：不产生新输入，按挂起的 tool_calls 继续跑（文本与附件都被忽略）
InputOutcome o2 = engine.handle(HarnessInput.of(session, null)
        .resume(true)
        .selectedAgent(o.getAgentName())      // ★ 必须是本轮生效代理，不能换回主代理
        .selectedModel(o.getModelName()));
```

`resume(true)` 只是**意愿表达**：引擎在写入决策后自检「决策命中挂起任务 + 本批已齐备 + 显式要求」三项，全成立才返回 `TASK`，否则返回 `HITL` 并携带事实（`isHitlApplied()` / `getPendingHitlCount()`）。所以调用方只需 `switch (kind)`，不必自己数整批是否齐备。

### 2.9 派生与程序轮次

```java
// derive：用「本轮的全部属性」换一段新正文（命令产物、队列续发、重排都走它）
HarnessInput next = input.derive("按新目标重跑一遍测试");   // commandAware(false)、作用域与来源一并带上

// ofProgram：与 ofUser 对称，明确表示由后台/调度器发起的一轮
HarnessInput program = HarnessInput.ofProgram(session, prompt, "scheduler").locale(locale);
```

`ofProgram` 与普通输入工厂 `of` 对称，但有明确的程序轮标记；不识别命令与提及（`commandAware/agentAware` 均关闭）、忙时直接 `REJECTED(busy)`（`whenBusy` 固定为 `REJECT`）、`outcome.getDispatchOrigin()` 为该轮带上回复路由来源。

---

## 三、二段处理：`handle` + `InputOutcome`

**两段式**是理解本模块的主线：

| 段 | 谁做 | 做什么 | 是否启动推理 |
|---|---|---|---|
| 第一段 | `engine.handle(input)` | HITL 决策 → 续流分流 → 空输入判空 → 命令识别执行 → 子代理解析 + 附件装配 → Prompt 构建 → 请求装配 | **否**，全部同步完成 |
| 第二段 | 调用方读 `InputOutcome` | 按 `getKind()` 选动作；只有 `TASK` 才订阅 `getRequest().stream()` | 是，时机与线程由调用方决定 |

第一段**永不启动推理**。这正是你能在两段之间插入自己的准备动作（登记忙碌标记、复位流门、开 SSE 响应头、挂取消钩子）的原因。

### 3.1 `handle` 内部按固定顺序做事，顺序本身是语义

| 步骤 | 动作 | 说明 |
|---|---|---|
| 0 | 受理判定 | 引擎已关闭 → `REJECTED(engine_closed)`；会话归属（非持有 → `not_owner`）→ 作用域预检（锁外；`scopeRequired` 且解析不到 → `scope_unavailable`）→ HITL 挂起拦截 → 忙态放行 / 入积压 / 拒绝 → 占位；未通过时直接返回 `DEFERRED` / `REJECTED` |
| 0.5 | `onInput` 钩子 | 扩展仍可在这里设置 `input.scope(...)`，装配时以显式作用域为准 |
| 1 | HITL 决策 | **优先于空输入判空**：审批请求通常不带文本；带 `resume(true)` 时同一次调用**尝试**续流 |
| 2 | 续流分流 | `resume(true)` 直接装配请求，不解析文本 |
| 3 | 空输入判空 | 无文本且无附件 → `IGNORED` |
| 4 | 命令识别与执行 | 有附件或 `commandAware(false)` 时不当作命令 |
| 5 | 子代理解析 + 附件前缀 | 解析 `@name` 前缀，文件引用拼 `[附件: x]` |
| 6 | Prompt 构建 | 多模态内容块、来源 / 附件 / 子代理元数据 |
| 7 | 请求装配 | 模型回退链 + 子代理 + `ReActRequest` |

### 3.2 六种结局：`getKind()`

<b>kind 只回答「你该做什么」，不回答「输入是什么」。</b>「这条输入是不是命令」属于<b>事实</b>，由 `isCommand()` / `getCommandName()` 读回。因此「命令触发的任务」与「用户手输的任务」共用 `TASK` 一个分支，差异只体现在「有没有回执」这份数据上。

| Kind | 你的动作 | 读什么 |
|---|---|---|
| `TASK` | 执行 `getRequest()`；`isCommand()` 为 true 时先渲染 `getCommandOutput()` | `hasReply()` / `getAgentName()` / `getModelName()` / `getSelectedSkills()` / `getSelectedMcps()` |
| `REPLY` | 渲染 `getCommandOutput()` 后收尾（涵盖「命令已执行」与「命令在此渠道不可用」两种事实） | `getCommandName()` / `getCommandOutput()` |
| `HITL` | 决策已写入但未续流；按事实分流（见 3.5） | `isHitlApplied()` / `getPendingHitlCount()` / `getHitlCards()` / `getAgentName()` |
| `IGNORED` | 无事可做 | — |
| `DEFERRED` | 会话忙，已进积压；等这一轮结束后续发 | `getBacklogPosition()`（从 1 计） |
| `REJECTED` | 未受理，渲染 `getRejectDetail()` 后收尾 | `getRejectReason()`（`RejectReason`，线上值 `.code()`） |

`RejectReason` 的取值：`BUSY` / `HITL_PENDING` / `ATTACHMENTS_NOT_DEFERRABLE` / `BACKLOG_UNAVAILABLE` / `NOT_OWNER` / `SCOPE_UNAVAILABLE` / `SCOPE_NOT_DEFERRABLE` / `ENGINE_CLOSED`（`SESSION_NOT_FOUND` 由外层「只查不建」取会话失败时使用，`handle` 不会给出）。

另外三个不体现在 kind 里的常用成员：

- `isBesideRunning()`：本条是「忙时可执行命令」，在正在运行的任务旁边执行（如 `/interrupt`），不要改写回复路由；
- `isDispatched()` / `getDispatchOrigin()`：本轮属于程序派发（积压续发）；
- `discard()` / `afterRun(Runnable)`：拿到 `TASK` 却不执行时释放占位（幂等）；登记「本轮终态后」回调——**积压续发应挂在这里**。

### 3.3 完整示例：一个能接产品的引擎侧外壳

> `EngineShell` 是**文档内的示例类**，没有对应的 `org.noear.*` 可 import——请直接复制到项目里改。harness 提供的是 `HarnessEngine` / `HarnessInput` / `InputOutcome` 这些零件。

```java
import org.noear.solon.ai.agent.AgentEvent;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.agent.react.RunEndEvent;
import org.noear.solon.ai.agent.react.task.ReasonDeltaEvent;
import org.noear.solon.ai.agent.react.task.ToolCallStartEvent;
import org.noear.solon.ai.agent.react.intercept.HITLPendingEvent;
import org.noear.solon.ai.agent.react.intercept.HITLAction;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.harness.agent.ToolName;
import org.noear.solon.ai.harness.command.builtin.ClearCommand;
import org.noear.solon.ai.harness.command.builtin.HelpCommand;
import org.noear.solon.ai.harness.command.builtin.ModelCommand;
import org.noear.solon.ai.harness.hitl.HitlCard;
// 其余：org.noear.solon.ai.harness.{HarnessEngine, InterruptMode}、harness.input.{HarnessInput, InputOutcome, InputAttachments}、org.noear.solon.ai.agent.AgentSession

public class EngineShell {
    private final HarnessEngine engine;
    private final AgentSession session;

    public EngineShell(String workspace) {
        this.engine = HarnessEngine.of(workspace, ".solon/")
                .sessionProvider((id, parentId, create) -> InMemoryAgentSession.of(id))
                .modelAdd(new ChatConfig().then(cfg -> {
                    cfg.setName("deepseek");
                    cfg.setApiUrl("https://api.deepseek.com");
                    cfg.setApiKey(System.getenv("DEEPSEEK_API_KEY"));
                    cfg.setModel("deepseek-chat");
                }))
                .defaultModel("deepseek")
                .toolsAdd(ToolName.TOOL_ALL_FULL)   // 含 hitl 才有审批事件
                .hitlEnabled(true)
                .build();

        this.session = engine.getSession("demo");

        // 命令必须显式注册（§5.1）：不注册则 /help 按普通消息处理
        engine.getCommandRegistry().register(new HelpCommand());
        engine.getCommandRegistry().register(new ClearCommand());
        engine.getCommandRegistry().register(new ModelCommand());
    }

    /** 一次完整输入：附件由调用方先落盘，再交给引擎装配 */
    public void send(String text, InputAttachments attachments, String selectedAgent) {
        // ===== 第一段：一次同步调用，装配出「该做什么」 =====
        InputOutcome outcome = engine.handle(HarnessInput.of(session, text)
                .attachments(attachments)
                .selectedAgent(selectedAgent)
                .trimContent(true)
                .terminal(true));          // 命令行外壳：放行 terminalOnly 命令

        // ===== 第二段：按 kind 分派 =====
        switch (outcome.getKind()) {
            case TASK:     onTask(outcome);  break;
            case REPLY:    onReply(outcome); break;
            case HITL:     onHitl(outcome);  break;
            case DEFERRED: onText("\n[已排队] 第 " + outcome.getBacklogPosition() + " 位"); break;
            case REJECTED: onText("\n[未受理] " + outcome.getRejectDetail()); break;
            case IGNORED:  break;
        }
    }

    private void onTask(InputOutcome outcome) {
        // 命令触发的任务：回执 + 任务并存，谁先谁后由你定（这里选「先回执」）
        if (outcome.hasReply()) {
            onText(outcome.getCommandOutput());
        }

        // ★ 两段之间是唯一的插入点：忙碌标记 / 流门复位 / 响应头，都必须早于订阅
        markBusy(true);
        try {
            outcome.getRequest().stream()
                    .doOnNext(this::render)
                    .doOnError(err -> onText("\n[错误] " + err.getMessage()))
                    .blockLast();
        } finally {
            markBusy(false);
        }
    }

    private void onReply(InputOutcome outcome) {
        if (outcome.hasReply()) {
            onText(outcome.getCommandOutput());
        }
    }

    /** HITL 决策已写入会话：按事实决定后续动作（不只看 kind） */
    private void onHitl(InputOutcome outcome) {
        if (outcome.isHitlApplied() == Boolean.FALSE) {
            onText("\n[审批卡已失效]");          // 过期卡：切勿续流，否则会把上一轮问题重跑一遍
            return;
        }
        if (outcome.getPendingHitlCount() == 0) {
            // 本批已齐备但没传 resume：自行续流（传了 resume 的话引擎已直接返回 TASK）
            resume(outcome.getAgentName(), outcome.getModelName());
            return;
        }
        // 本批尚有未决卡：展示下一张未决卡，等用户继续点
        for (HitlCard card : outcome.getHitlCards()) {
            if (card.isDecided() == false) {
                onText("\n[待审批] " + card.getToolName() + " " + card.getArgs());
                break;
            }
        }
    }

    /** 提交一条审批决策：一次调用完成「写决策 + 尝试续流」，之后只 switch kind */
    public void decide(String callUuid, String action, String note) {
        InputOutcome outcome = engine.handle(HarnessInput.of(session, null)
                .hitl(HITLAction.of(action), callUuid)   // 协议字符串 → 枚举，脏值显式报错
                .hitlOutput(note)                        // 可选：改写工具返回值
                .resume(true));

        if (outcome.getKind() == InputOutcome.Kind.TASK) {
            onTask(outcome);
        } else {
            onHitl(outcome);
        }
    }

    /** 续流：只在「没传 resume 却已齐备」的写法下需要 */
    private void resume(String agentName, String modelName) {
        InputOutcome resumed = engine.handle(HarnessInput.of(session, null)
                .resume(true)
                .selectedAgent(agentName)     // ★ 必须是生效代理
                .selectedModel(modelName));

        if (resumed.getKind() == InputOutcome.Kind.TASK) {
            onTask(resumed);
        } else {
            onText("\n[未受理] " + resumed.getRejectDetail());
        }
    }

    /** 停止：一步到位（连带清队列）；只停流不停队列用 CANCEL_STREAM */
    public boolean stop() {
        return Boolean.TRUE.equals(engine.interrupt(session, InterruptMode.INTERRUPT_ALL).getValue());
    }

    private void render(AgentEvent e) {
        if (e instanceof ReasonDeltaEvent) {
            onText(((ReasonDeltaEvent) e).getText());            // isThinking() 可区分思考段
        } else if (e instanceof ToolCallStartEvent) {
            onText("\n[调用工具] " + ((ToolCallStartEvent) e).getToolName());
        } else if (e instanceof HITLPendingEvent) {
            ((HITLPendingEvent) e).getPendingTasks()
                    .forEach(t -> onText("\n[待审批] " + t.getToolName()));
        } else if (e instanceof RunEndEvent) {
            onText("\n" + ((RunEndEvent) e).getText());          // 最终答复
        }
    }

    private void onText(String s)    { System.out.print(s); }
    private void markBusy(boolean b) { /* 自管：Web 端在这里复位流门 / 注册 Disposable */ }
}
```

注意 `TASK` 分支里的 `hasReply()`：命令触发的任务（如 `/queue` 入队后立刻开跑）回执与任务并存，那份回执同样出自默认缓冲工厂。

### 3.4 事件类型

`getRequest().stream()` 推的是同一套 `AgentEvent`，按需 `instanceof` 分流：

| 事件类 | 何时推 | 可取 |
|---|---|---|
| `ReasonStartEvent` / `ReasonEndEvent` | 一轮推理开始 / 结束 | — |
| `ReasonDeltaEvent` | 推理增量（逐字） | `getText()`、`isThinking()` |
| `ActionStartEvent` / `ActionEndEvent` | 一批工具调用开始 / 结束 | `getToolCalls()` |
| `ToolCallStartEvent` / `ToolCallEndEvent` | 单个工具调用开始 / 结束 | `getToolName()` |
| `PlanEvent` | 计划阶段 | 计划内容 |
| `RunStartEvent` / `RunEndEvent` | 整轮运行开始 / 结束 | `RunEndEvent.getText()` 为最终答复，`getMetrics()`、`getLlmErrorType()` |
| `HITLPendingEvent` | 拦截到待审批工具（需 HITL 三条件齐备） | `getPendingTasks()` |
| `LlmErrorEvent` | 模型调用出错 | 错误分类 |
| `ContextSizeEvent` | 触发历史压缩 | 压缩前后规模；`getTrigger()`（`TOKENS` / `FORCE`）、`getCompressionCount()`（本次任务累计压缩次数，新任务清零、续流沿用）、`getSummaryTokenCount()`、`isSummaryTruncated()` / `isSummaryIncomplete()` |
| `TaskWrapEvent` | 子代理（`task` / `task_start`）的事件，包一层转给父流 | `getParentCallId()`、`getTaskId()`、`getTaskAgentName()` / `getTaskDescription()` / `getTaskPrompt()`、`isBackground()`、`getRealEvent()`（§6.3） |
| `TaskNoticeEvent` | 后台任务结果在本轮推理前自动送达时 | `getReport()`：任务报告（同 `TaskTalent.META_TASK_REPORT`，§6.3） |

### 3.5 HITL 续流的四条不变量

1. **决策与续流合并为一次 `handle`**——`.hitl(action, callId).resume(true)`，一次调用后只 `switch (kind)`：`TASK` 即已续流，`HITL` 则读事实处理。不要自己分两次（先 `.hitl(...)` 再 `.resume(true)`）：那个序列需要你自己判断整批是否齐备。
2. **续流要 `.resume(true)` 且不传正文**——传了也会被忽略。
3. **代理名必须沿用 `outcome.getAgentName()`**——它是「本轮生效代理」；trace 按代理名分 key，换回主代理会取不到挂起的 `tool_calls`，表现为续跑空转。
4. **续流时机由引擎判定，你只管事实**——不要用 `HitlCard.list(session)` 自己数整批是否齐备（该集合含已决策项）；齐备判定统一读 `outcome.getPendingHitlCount()`，该集合只用于「展示下一张未决卡」（`HitlCard.next(session)` / `HitlCard.undecided(session)` / `HitlCard.pendingCount(session)`）。

`HITL` 态的三种情形：

| 情形 | 判据 | 该做什么 |
|---|---|---|
| 本批已齐备但未传 `resume` | `isHitlApplied()==true` 且 `getPendingHitlCount()==0` | 自行续流（传 `getAgentName()` / `getModelName()`） |
| 本批尚有未决卡 | `isHitlApplied()==true` 且 `getPendingHitlCount()>0` | 展示 / 等待下一张卡；**切勿续流**（会带走未决任务） |
| 过期审批卡 | `isHitlApplied()==false` | 提示卡已失效并丢弃；**切勿续流**（空提示词会回落 `originalPrompt`，把上一轮问题重跑一遍） |

### 3.6 受理控制：几个容易写错的判定

| 判定 | 含义 | 用在哪 |
|---|---|---|
| `engine.status(session).isBusy()` | 有活跃流 | 流生命周期、事件编排 |
| `engine.status(session).isOccupied()` | 不应开新回合（含 HITL 挂起、受理窗口） | **受理判定** |
| `engine.status(session).hasPendingHitl()` | 有待决策的工具调用 | 提示文案、前端状态 |
| `engine.status(session).isRemovable()` | 不占用**且**没有仍在执行的子任务（`getRunningSubtaskCount()`，本进程内） | **删除 / 清空会话前**（§6.3） |

> 子任务刻意不算进 `isOccupied()`：父流被取消后子任务可能还在收尾，它不妨碍接新输入（算进去会卡住积压续发），但这时删掉会话，子任务结束时会把子会话写回来。

- **占位跟着请求走**：返回 `TASK` 时会话保持占用，直到 `getRequest().stream()` 被订阅（订阅时运行流先登记、占位后释放，无空档——把订阅调度到别的线程也安全）或 `call()` 结束；
- 拿到 `TASK` 却不执行时调 `outcome.discard()`（幂等），否则要等 `admissionTimeoutMs` 超时才释放；
- 判断「忙态是否放行」用引擎，不要自己解析命令名再查注册表：`engine.isRunnableWhenBusy(input)`、`engine.resolveCommand(input)`（未以命令前缀开头 / 只有前缀 / 未注册 → null）；
- HITL 挂起时普通输入会被拒（`hitl_pending`）而不入积压——入积压会让指令堆在审批之后一次性执行。审批决策、`resume(true)`、忙时可执行命令与程序派发轮次豁免。

### 3.7 停止

停一个会话只需要一次调用（`/interrupt` 命令走的也是它）：

```java
engine.interrupt(session, InterruptMode.INTERRUPT_ALL);   // 停流 + 清空队列 + 暂停 goal（用户点「停止」的默认解）
engine.interrupt(session, InterruptMode.CANCEL_STREAM);   // 只停流：不写取消消息、不动队列
engine.interrupt(session, InterruptMode.PREEMPT_STREAM);  // 新一轮腾位：不推取消代数
```

> 用 `HarnessHost` 发起运行的宿主，停止要调 `host.interrupt(tenant, sid)`，不要直接调 `engine.interrupt`：流虽然能停，但 host 不知道这一轮被取消了，取消屏障不生效，终态原因记为 `EXTERNAL`（见 host README §4.6）。

| 写法 | 队列 | 取消消息 | 取消代数 | 适用 |
|---|---|---|---|---|
| `INTERRUPT_ALL` | 清空 | 补写（带 `META_RUN_ID`） | 推进 | 用户主动停（回调各扩展的 `onSessionInterrupt`） |
| `CANCEL_STREAM` | 不动 | 不写 | 推进 | 程序停流：新目标顶掉旧轮次（goal / 自动循环） |
| `PREEMPT_STREAM` | 不动 | 不写 | **不推进** | 旧流本该自然结束（Stop-Replace） |

三种方式都先检查会话归属：多节点部署时，非持有节点什么都不做，返回 `NOT_OWNER`（`getOwner()` 为持有者，由宿主转发）。

停止会影响哪些东西：

| 对象 | 停止后的表现 |
|---|---|
| 当前一轮 | 三种方式都停。靠线程中断实现：卡在不可中断的阻塞调用里时，要等这次调用返回才停下 |
| 子代理（`task` / `task_start`） | 三种方式都会一起停下，结果按失败（`cancelled` / `interrupted`）返回，可凭 `task_id` 接着做（§6.3「结果」） |
| 积压（queue） | 只有 `INTERRUPT_ALL` 清空（`QueueExtension#onSessionInterrupt`）；另外两种保留，本轮结束后续发 |
| 插话（steer） | 停止后再插话一律 `NOT_RUNNING`（§4.8） |
| 待审批（HITL） | 不撤销：审批挂起时本来就没有在跑的流，停止返回 `false`，卡仍可决策续流 |
| goal | `INTERRUPT_ALL` 在停流之前把 goal 暂停并摘调度（`GoalExtension#onSessionInterrupt`），可用 `goal.resume(sid)` 恢复；另外两种不动 goal，被停的那一轮跳过、下一轮照常调度（goal README 6.8） |
| loop | 只停当前一轮，定时任务保留（loop 有意不实现 `onSessionInterrupt`） |

四条必知语义：

- 返回值 `true` = 确实停掉了一条活跃流；`false` = 当前没有已登记的活跃流，但**取消代数仍会推进**（能拦住「随后才到」的幽灵流），不要当成「点击无效」；
- 取消以 `onComplete` 收尾，**不走 `onError`**：用户主动停止是正常结束，别用 `doOnError` 判定失败；
- 取消的轮次不会推 `RunEndEvent`（避免把占位文本当最终答复）；
- 需要自定义终态时序（Web 要先落库、发 error/done、最后才停流）时用两段式：

```java
try (InterruptPlan plan = engine.prepareInterrupt(session)) {
    if (plan == null) { return; }                    // 只在 session 为 null 时出现
    if (plan.isNotOwner()) { forwardTo(plan.getOwner()); return; }   // 非持有节点：空计划，什么都没做
    if (!plan.hasActiveRun()) { emitFallbackDone(); return; }        // 没有在跑的流（队列已清、代数已推进）

    plan.writeCancelEarly();                        // ① 取消消息先落库（幂等）
    emitError(InterruptPlan.cancelText(session));   // ② 渠道事件（按会话语言取文案，§1.5）
    emitDoneOnce();                                 // ③ 停流前发 done
    plan.commit();                                  // ④ 停流（幂等；已提前落库就不再写）
}
```

> 必须闭合：认领意味着句柄已从登记表摘下，忘记 `commit()` 会留下一条再也无法取消的孤儿流（`close()` 等价 `commit()`）。
> `writeCancelEarly()` 只在 `hasActiveRun()==true` 时生效，用途是让取消消息先于渠道事件落库；不调用时由 `commit()` 补写，一次中断只写一次。

---

## 四、场景示例

### 4.1 命令行（CLI）：终端能力 + 实时回执

CLI 与其它端的两点差异：`terminal(true)`，以及命令回执要**实时写终端**（而不是攒到最后一并取回）。

```java
public void send(String line, Terminal terminal) {
    InputOutcome outcome = engine.handle(HarnessInput.of(session, line)
            .terminal(true)                          // 放行 terminalOnly 命令，/exit 不被拦截
            .commandOutputFactory(in -> new CliCommandOutput(terminal)));  // 回执边执行边写

    switch (outcome.getKind()) {
        case TASK:     outcome.getRequest().stream().blockLast(); break;   // 回执已由工厂写过，不再打印
        case REPLY:    break;                                             // 同上
        case HITL:     printPending(session); break;
        default:       System.out.println(outcome.getRejectDetail()); break;  // DEFERRED / REJECTED
    }
}
```

- `CliCommandOutput` 是你自己实现的 `CommandOutput`（`println` / `color` / `requestAgentTask` 三个方法），不是框架类；不配工厂时默认 `BufferedCommandOutputFactory`，回执走 `outcome.getCommandOutput()` 一次取回。
- 工厂只收一个参数 `CommandInput`（想按渠道区分输出时读它），输出对象只管写，不持有会话、参数或语言。
- `terminal` 是**输入属性**：`CommandInput.isTerminal()` 由它决定；输出侧看 `CommandOutput.supportsAnsi()`，为真时 `output.color(...)` 才加 ANSI 序列。

### 4.2 Web / SSE：流式输出

```java
@Post
@Mapping("/chat/{sid}")
public SseEmitter chat(String sid, String text, Context ctx) {
    AgentSession session = engine.requireSession(sid);

    InputOutcome outcome = engine.handle(HarnessInput.of(session, text)
            .origin(InputOrigin.of("web", userId(ctx), sid, null))
            .whenBusy(BusyPolicy.REJECT));                  // 一问一答型 HTTP：忙就拒，别排

    SseEmitter sse = new SseEmitter(0L);                   // 响应体先建（两段之间插入）

    switch (outcome.getKind()) {
        case TASK: {
            Disposable d = outcome.getRequest().stream()
                    .map(this::toFrame)
                    .subscribe(f -> send(sse, f),
                            err -> sse.error(err),
                            () -> { sse.complete(); drain(session); });
            registerDisposable(session, d);                // 先注册再订阅＝不出现空闲窗口
            break;
        }
        case REPLY:    sendAndComplete(sse, outcome.getCommandOutput()); break;
        case DEFERRED: sendAndComplete(sse, "排队中（第 " + outcome.getBacklogPosition() + " 位）"); break;
        case REJECTED:
            if (outcome.getRejectReason() == RejectReason.HITL_PENDING) {
                sendAndComplete(sse, "有待审批工具：" + HitlCard.next(session).getToolName());
            } else {
                sendAndComplete(sse, outcome.getRejectDetail());
            }
            break;
        case HITL:
        case IGNORED:  sse.complete(); break;
    }
    return sse;
}
```

要点：

- `handle` 第一段同步完成、不启动推理，所以你可以在两段之间做「开 SSE 头 → 注册 `Disposable` → 订阅」；
- 引擎**不内置 `subscribeOn`**：调度权归你，需要切线程自己 `subscribeOn`；
- 审批用同一条 HTTP 接：`engine.handle(HarnessInput.of(session, null).hitl(...).resume(true))`，`TASK` 就开新流。

### 4.3 IM / 推送：来源身份与异步投递

IM 场景没有「请求-响应」的天然时序，靠 `origin` 决定回执发回哪里，且默认排队（`BusyPolicy.QUEUE`，需装 queue 插件）。

```java
public void onMessage(ImMessage msg) {
    AgentSession session = engine.getSession(msg.getChatId());

    InputOutcome outcome = engine.handle(HarnessInput.of(session, msg.getText())
            .origin(InputOrigin.of("dingtalk", msg.getSenderId(), msg.getChatId(), msg.getId())));

    switch (outcome.getKind()) {
        case TASK:     outcome.getRequest().stream().subscribe(e -> push(msg, e)); break;
        case REPLY:    pushText(msg, outcome.getCommandOutput()); break;
        case DEFERRED: pushText(msg, "已排队（第 " + outcome.getBacklogPosition() + " 位）"); break;
        default:       pushText(msg, outcome.getRejectDetail()); break;
    }
}
```

- 异步订阅时用 `outcome.afterRun(...)` 挂「本轮终态后」的续发，不要让队列悬着；
- 忙时可执行命令（`/interrupt`、`/steer`）会通过与运行中的流并行执行，`outcome.isBesideRunning()` 为 true 时不要改写回复路由。

### 4.4 同步一问一答

```java
AgentSession session = engine.getSession("cli-" + n);

String answer = engine.handle(HarnessInput.of(session, question)
        .whenBusy(BusyPolicy.REJECT))    // 一问一答：排队的那一轮没人接续发
        .call()
        .getContent();
```

`outcome.call()` / `outcome.stream()` 只在 `TASK` 上有意义（前者抛 `IllegalStateException`、后者返回 `Flux.error`），所以要先判 kind，不要用它们取代 `switch`。长任务请走流式，否则无法中途取消、也拿不到过程事件。

### 4.5 多模态输入：图片 + 文件引用

```java
// 1) 调用方先落盘（各端规则不同），把结果交过来
Path saved = saveToWorkspace(session, upload);            // 如 .files/uploads/a.png

InputAttachments atts = InputAttachments.of()
        .media(ImageBlock.ofBase64(upload.getBase64(), "image/png")
                .filePath(relWorkspace(saved)))            // 模型也能看到相对路径
        .reference(relWorkspace(report));                   // 大文件只给引用，由代理自己读

InputOutcome outcome = engine.handle(HarnessInput.of(session, "对比这两张图的差异")
        .attachments(atts));
```

- 有附件时不识别命令（`/path/x.png` 不会被当命令）；
- 带附件的输入**不进积压**：会话忙时返回 `REJECTED(attachments_not_deferrable)`；
- `InputAttachments.isAllImages()` 可判断「是否纯图片」，用于选择模型（多模态 vs 文本模型）。

### 4.6 指定或委派子代理

```java
// ① 输入里的提及（必须是有效子代理名，否则整段原样交给主代理）
engine.handle(HarnessInput.of(session, "@bash 列出所有 Java 文件"));

// ② 请求体显式指定（面板/桌面端用法，优先级最高）
engine.handle(HarnessInput.of(session, "列出所有 Java 文件").explicitAgent("bash"));

// ③ 选择器兜底（前两者都没命中时才生效）
engine.handle(HarnessInput.of(session, "列出所有 Java 文件").selectedAgent("bash"));

// 查看实际生效的子代理
InputOutcome o = engine.handle(...);
System.out.println(o.getAgentName());     // "bash" 或 null（主代理）
```

主代理还会在运行中通过工具自动委派（宿主无需写代码）：`task`（单个任务，同步）、`task_start` / `task_wait` / `task_stop`（后台并行，按会话所选模型的并发上限排队），都不在 `*` 里，只有 `**` 包含。子代理只能用一层委派、且不能使用 `hitl`（挂起后无人能决策）。细节见第六章。

### 4.7 命令驱动的二段任务

命令内部要触发 Agent 任务时，只声明意图，不自己开流：

```java
public class ReviewCommand implements Command {
    @Override public String name() { return "review"; }
    @Override public String description(@Nullable Locale locale) { return "审查当前改动"; }

    @Override
    public void execute(HarnessEngine engine, CommandInput input, CommandOutput output) {
        output.println("开始审查…");                                  // 回执
        output.requestAgentTask("请审查本次改动里的并发问题", "deepseek");  // 任务意图
    }
}
```

`CommandDispatcher` 在分发尾部把这个意图交回引擎的同一个入口 `engine.handle(...)` 完成二段装配：二段输入由 `HarnessInput#derive` 派生（本轮属性、语言、视野、显式作用域、来源、宿主域属性一并带上，`commandAware(false)` 不再识别命令），`InputOutcome.getKind()` 因此返回 `TASK`、`isCommand()` 为 true、`getCommand()` 可用，并且 `hasReply()` 为 true。调用方按 kind 分路由即可，不要自己再拼 Prompt 或开流。

意图只有两个字段：`prompt`（**为空表示续流**，如 `/continue`）、`model`（为空沿用本轮选择，再回退会话级）。

### 4.8 排队与忙态

```java
// ① 文本路径：会话忙时自动入积压（需装 queue 插件）
InputOutcome o = engine.handle(HarnessInput.of(session, "顺便更新 README"));
if (o.getKind() == InputOutcome.Kind.DEFERRED) {
    System.out.println("排队第 " + o.getBacklogPosition() + " 位");
}

// ② 拿到 TASK 后决定不跑：释放占位
o.discard();

// ③ 续发积压：挂在本轮终态之后（不要和终态回调抢时序）
o.afterRun(() -> drain(session));      // drain 内部用 queue 的 claim 拿队首，再 handle(claim.getItem().toInput(session))
```

要点：

- 没装 queue 时忙态直接 `REJECTED(busy)`（无处可延）；
- 显式 `scope` 进积压只保存名单类维度，续发时与最新解析结果取交集（只会变窄）；
- 「停」是彻底的：`INTERRUPT_ALL` 会清空队列；要「停当前、留队列」用 `CANCEL_STREAM`；
- 插话（steer）与 interrupt 互斥：`interrupt` 之后 `activeRunId` 已清，`steer` 恒为 `NOT_RUNNING`，想「先停再改」只能走排队。

### 4.9 程序轮次：后台 / 定时任务

后台发起的一轮（定时器、调度器、外部事件）有两种写法。

**推荐：投进程序收件箱**（goal、loop、后台任务完成通知都走这条路）：

```java
CompletableFuture<RoundResult> f = engine.submitProgram(session,
        ProgramRound.of("scheduler", () ->                      // 派发那一刻才渲染；返回 null = 已过期，丢弃
                Rendered.of(HarnessInput.ofProgram(session, prompt, "scheduler")
                        .locale(engine.getLocale())))          // 语言跟着创建这一轮的上下文走
            .coalesce("daily-report")                           // 可选：同会话、同通道仍在排队的同键条目只保留一条
            .whenBusy(ProgramRound.WhenBusy.DROP));             // 可选：现在派不了就丢弃（缺省 REQUEUE 排队）

RoundResult r = f.get();   // COMPLETED / MAX_TURNS / SUSPENDED / CANCELLED / FAILED / DROPPED
```

- **用户优先**：会话被占用（含待审批）或有用户积压时不派发；同一会话一次只派一条，先进先出。用户输入不会被待派发的程序条目挡住。
- **没人认领时**：缺省 `WhenUnclaimed.RUN_HEADLESS`，由引擎在后台线程跑完，事件不往外推；`WhenUnclaimed.SKIP` = 没有派发器认领就不投。
- **要把这类轮次显示给用户**：宿主注册一个派发器 `engine.addProgramDispatcher(channel, claim, in -> pool.execute(() -> route(engine.handle(in))))`，`route` 就是处理用户输入的那个方法。派发器不得阻塞；收到的 `in` 带着派发票据，要原样交给 `handle`，不要重建；拿到 `TASK` 不执行就 `discard()`。`ProgramDispatcher#held(...)` 在后台任务达到连续唤醒上限、本次不开轮时回调，只用于展示（§6.3）。用 `HarnessHost` 时由骨架自动注册（[host README §6](../solon-ai-harness-host/README.md)）。
- **结果**：`getFinalText()` / `getTotalTokens()` / `getSucceededTools()` / `getError()`；`isStarted()` 表示已到首次推理；`DROPPED` 时看 `getDropCause()`（`stale` / `busy` / `overflow` / `unclaimed` / `rejected:<code>` 等）。用户停止、`/clear`、删除会话、引擎关闭时，排队中的条目以 `CANCELLED` 结束。

**直接调 `handle`**（调用方自己等结果、不需要排队和派发器）：

```java
InputOutcome o = engine.handle(HarnessInput.ofProgram(session, prompt, "scheduler")
        .locale(engine.getLocale()));

if (o.getKind() == InputOutcome.Kind.TASK) {
    String text = o.call().getContent();
} else if (o.getRejectReason() == RejectReason.BUSY) {
    // 跳过本轮（不是失败）：会话正忙
}
```

两种写法的共同点：`isProgram()` 为 true；不识别命令，缺省也不解析 `@子代理`（提示词就是用户原文时可在产出方 `.agentAware(true)`，loop 就是这样）；直接 `handle` 时忙则 `REJECTED(busy)`，不进积压。`outcome.isDispatched()` 只表示「积压续发线程上的一轮」，与程序收件箱无关。

### 4.10 多租户服务端（SERVER）

```java
HarnessEngine engine = HarnessEngine.of(wsRoot, ".solon/")
        .stateSource(stateSource)
        .sessionProvider(sharedProvider)                    // 共享存储 + 缓存
        .deployMode(DeployMode.SERVER)                      // 构建期校验模型 / defaultModel / scopeRequired
        .scopeResolver(InputScopeResolver.byPrincipal(...)) // 强制边界：按登录身份解析
        .sessionOwnership(SessionOwnership.namespaced(tenantId, delegate))  // 多节点单写者
        .cwdPolicy(path -> path.startsWith("/data/" + tenantId))           // 会话工作目录边界
        .runtimeMutable(false)                              // 运行期不许改引擎级配置
        .build();

// 每个输入带上主体身份：与会话主体不一致会被拒（SCOPE_UNAVAILABLE）
engine.handle(HarnessInput.of(session, text).principal(userId));
```

- 引擎池 `HarnessEnginePool`（也在 core）按 key 管理多个引擎实例，回收前用 `engine.isQuiescent()` 判断是否还有后台工作（已受理未结束的请求、程序收件箱里待派发或进行中的条目、仍在执行的子任务、各扩展的后台工作如活跃 goal / 定时任务）：

```java
HarnessEnginePool pool = HarnessEnginePool.builder(key -> buildEngine(key))
        .maxEngines(64)
        .idleTtl(Duration.ofMinutes(30))
        .build();

HarnessEngine engine = pool.get(tenantId);
```

- 会话归属：`engine.checkOwner(session)` / `requireOwner(id)`；非持有节点返回 `REJECTED(not_owner)`，`getRejectDetail()` 是持有者标识，据此转发。删除会话的请求同样要路由到持有节点（`isRemovable()` 只对本进程有效，§6.3）。
- 隔离模型、存储、容量与上线清单见 [docs/SAAS.md](docs/SAAS.md)。

---

## 五、命令

### 5.1 引擎不自带命令，调用方负责注册

`harness` 提供了命令框架与一批实现：通用基础命令在 `command.builtin`（`help` / `clear` / `model` / `rewind` / `rerun` / `continue` / `interrupt`），会话类命令随各插件自包含（`GoalCommand`、`LoopCommand`、`QueueCommand`、`SteerCommand`，由各自 Extension 在 `onAttach` 注册）。基础命令**不会自动注册**——「哪些命令可用」是端特性。裸引擎上 `handle(session, "/help")` 返回 `TASK` 而不是 `REPLY`。

```java
// 1) 构建期（SERVER 下只能这样，build() 末尾注册表封口）
HarnessEngine engine = HarnessEngine.of(ws, ".solon/")
        .commandAdd(new HelpCommand())
        .commandLoad(engine.getWorkspaceSource(), "commands")     // Markdown 命令目录
        .build();

// 2) 运行期（仅 runtimeMutable 时）
CommandRegistry registry = engine.getCommandRegistry();
registry.register(new ClearCommand());
registry.load(FileMountSource.of(Paths.get(userHome, engine.getHarnessCommandsDir())), "");  // ~/.solon/commands/
registry.load(engine.getWorkspaceSource(), engine.getHarnessCommandsDir());               // ./.solon/commands/
```

注册后**不需要**配 `commandOutputFactory`：默认 `BufferedCommandOutputFactory` 已能把回执交给 `getCommandOutput()`。

### 5.2 写一个命令（代码方式）

```java
public class StatusCommand implements Command {
    @Override
    public String name() {
        return "status";                     // 不含 "/" 前缀
    }

    @Override
    public String description(@Nullable Locale locale) {
        return "显示当前会话状态";
    }

    @Override
    public String[] examples(@Nullable Locale locale) {
        return new String[]{"/status"};
    }

    @Override
    public boolean terminalOnly() {
        return false;                        // true 时无终端能力的渠道不展示也不执行
    }

    @Override
    public boolean runnableWhenBusy() {
        return true;                         // 只读命令可在任务执行中运行
    }

    @Override
    public void execute(HarnessEngine engine, CommandInput input, CommandOutput output) {
        output.println("session = " + input.getSession().getSessionId());
        output.println("args    = " + input.getArgsJoined());
        output.println("color   = " + output.color("\033[32mOK\033[0m"));
    }
}

engine.getCommandRegistry().register(new StatusCommand());
```

命令拿到两个对象，读写分开：

| 对象 | 职责 | 内容 |
|---|---|---|
| `CommandInput` | 只读输入（`HarnessInput` 的只读包装） | 会话、命令名与参数、来源 `getOrigin()`、终端能力 `isTerminal()`、**生效语言** `getLocale()`、本轮属性（提示词、模型 / 子代理选择、技能 / MCP 视野、作用域、宿主域属性） |
| `CommandOutput` | 输出（端适配层） | `println` / `color` 回执、`requestAgentTask` 任务意图；CLI 实现实时写终端，Web / IM 默认是内存缓冲 |

> `HarnessInput` 本身仍可写（`onInput` 要改它），但命令拿不到可写对象；命令要派生新输入时用 `input.derive(text)`，返回全新的 `HarnessInput`。
>
> 命令默认**需要会话**（`requiresSession()` 为 true）：无会话的输入（`HarnessInput.of(null, "/xxx")`）由分发器统一回执「需要会话」，命令里 `input.getSession()` 因此不为 null。不碰会话的命令（如 `/help`、Markdown 命令）覆写为 false。

### 5.3 写一个命令（Markdown 方式）

放在 `<harnessHome>/commands/` 下即自动生效：

```markdown
---
description: 创建一个 git 提交
argument-hint: [message]
model: deepseek
---

检查 `git status` 与 `git diff`，然后用下面的信息创建提交：

$ARGUMENTS
```

| 变量 | 含义 |
|---|---|
| `$ARGUMENTS` | 全部参数拼接为单个字符串 |
| `$1` `$2` `$3` ... | 按位置取单个参数 |

子目录即命名空间：`commands/deploy/staging.md` → `/deploy:staging`。

### 5.4 自定义命令输出

`commandOutputFactory(...)` **是可选项**：不设时分发器自动用 `BufferedCommandOutputFactory.INSTANCE`，回执写内存、从 `InputOutcome.getCommandOutput()` 一次取回。需要接管回执输出方式（实时写终端、自定义分页）时才提供工厂：

```java
InputOutcome outcome = engine.handle(
        HarnessInput.of(session, "/help")
                .commandOutputFactory(in -> new MyTerminalCommandOutput(terminal)));
```

工厂只收一个参数 `CommandInput`（想按渠道区分输出时读它），输出对象只管写，不持有会话、参数或语言。终端能力是**输入属性**（`HarnessInput.terminal(true)`），不是工厂属性。

### 5.5 改前缀

```java
HarnessEngine.of("/data/work", ".solon/")
        .commandPrefix("::")   // 默认 "/"
        .agentPrefix("#")      // 默认 "@"
```

改前缀后原前缀自动降级为普通文本。

---

## 六、子代理

### 6.1 内置子代理

内置定义随包发布在 `META-INF/solon/ai/harness/agents/`：

| 代理 | 工具集 | 定位 |
|---|---|---|
| `general` | `*` | 通用全能，其它子代理不合适时的默认解 |
| `bash` | `list, read, bash` | 命令行执行（无文件写权限） |
| `explore` | `code, list, read, grep, glob, bash, skill, webfetch, websearch, codesearch` | 信息探索（无写权限；`bash` 受定义里的 `permissionRules` 约束，只放行 `git log/show/diff/blame/status` 等只读命令，见 [docs/hitl.md](docs/hitl.md) §9.2） |
| `plan` | `code, todo, list, read, grep, glob, bash, skill, webfetch, websearch, codesearch` | 方案规划（无写权限；`bash` 的规则与 `explore` 相同，只放行只读命令） |
| `git-summary` | 无（`hidden: true`） | 生成提交摘要 |

内置子代理默认全部注册。不想要某个，按名字禁用；想换成自己的版本，注册同名定义（`addAgent` 优先于挂载目录，也可在构建期 `mountAdd` 的目录里放同名文件）：

```java
// 构建期禁用（SERVER 模式下也生效）
HarnessEngine engine = HarnessEngine.of(ws, ".solon/")
        // ...
        .disallowedAgentsAdd("bash")
        .build();

// 运行期禁用 / 恢复（STANDALONE；SERVER 只能在扩展的 onAttach 里调，build() 之后调抛 IllegalStateException）
engine.getAgentManager().disallowAgent("plan");
engine.getAgentManager().allowAgent("plan");
engine.getAgentManager().getDisallowedAgents();   // 只读视图

// 替换：同名定义优先于内置
engine.getAgentManager().addAgent(AgentDefinition.builder()
        .name("explore").description("...").systemPrompt("...").toolsAdd("read", "grep").build());
```

可用的判定（`AgentManager#isAvailable`）：定义没有标 `enabled: false`，且名字不在禁用名单里。不可用的子代理：

- `getAgents()` 不列出（模型看到的 `<available_agents>`、CLI 补全等都看不到），`getAgent` 抛异常，`getAgentOrNull` 与 `engine.resolveAgent` 返回 `null`；
- 按名字也调不到：`task` / `task_start` 报找不到子代理，`@提及`、`explicitAgent`、`selectedAgent` 视为无效，**整段回落主代理**。宿主若程序化指定某个子代理（如 `selectedAgent("git-summary")`），调用前应先判 `engine.resolveAgent(session, name) != null`，否则会悄悄由主代理执行；
- 运行时注册的同名定义不可用时，不再往挂载目录里找：同名覆盖文件写 `enabled: false` 就是停用该代理（含内置代理）；
- `hasAgent` 仍按「名字已被占用」判断（含不可用的定义）；
- 禁用名单按名字拦截，对同名的替换定义同样生效，「禁用」与「替换」不要对同一个名字混用；
- `allowAgent` 只撤销名单，定义里 `enabled: false` 的仍不可用。

```java
// 推荐：走两段式，由引擎装配请求（含命令识别与附件装配）
InputOutcome outcome = engine.handle(
        HarnessInput.of(session, "统计各语言的代码行数").explicitAgent("bash"));
outcome.getRequest().stream().blockLast();
```

> 直接用 `createSubagent(def).build()` 拿到的 `ReActAgent` 也能独立调用（`createSubagent` 只是把定义交给 `ReActAgent.Builder`），但那样就绕过了 `handle` 的命令识别与附件装配，只适用于「不走统一入口」的特例；该路径 `call()` 声明的异常是 `Throwable`，需自行捕获。

### 6.2 指定与解析的优先级

```
explicitAgent（请求体显式）  >  输入开头的 @提及  >  selectedAgent（选择器兜底）
```

无有效提及时整段原样交给主代理；名字不存在或子代理不可用（§6.1）时同样不剥离（除非 `agentNameValidator` 判定失败）。统一入口是 `engine.resolveAgent(session, name)`：先会话级，再引擎级，两层都只返回可用的定义。判断某个名字能否选用请用它，不要用 `hasAgent`（后者只表示名字被占用，禁用的也算）。

### 6.3 主代理委派（`task` / `task_start`）

主代理通过工具自动委派，宿主无需写代码：

```java
engine.setTaskEnabled(true);                  // 子代理任务总开关，默认 true（宿主可决定是否开放关闭）
engine.setTaskAsyncEnabled(true);             // 后台任务（task_start / task_wait / task_stop），默认 true
engine.setTaskDefaultConcurrency(5);          // 默认并发上限（会话模型没配 concurrency 时生效）
config.setConcurrency(2);                     // 模型级并发上限（配了就完全覆盖默认值，不再取 min）
```

#### 工具

| 工具 | 作用 |
|---|---|
| `task` | 同步委派一个任务，在调用线程上跑完再返回结果 |
| `task_start` | 后台启动一个任务（参数同 `task`），立即返回 `task_id` 与状态（`running` / `queued`）；要并行就在同一条回复里逐个调用，最后调一次不带 `task_id` 的 `task_wait` |
| `task_wait` | 等后台任务完成并取回结果：给 `task_id` 等这一个（并附上其余未取回任务的状态）；不给就等本轮全部未取回的都结束，按启动顺序一次返回全部结果（合计超过 24K 字符 时放不下的留到下次、提示再调一次，至少返回一个）；`timeout_ms` 到了只是先返回：已结束的照常取回，其余列出状态、继续跑 |
| `task_stop` | 停一个后台任务：排队中的不再启动，运行中的停下（可凭 `task_id` 接着做），已结束的返回它的结果 |

后三个工具跟着 `taskAsyncEnabled` 走（默认开启，与 `bashAsyncEnabled` 无关）：关闭后模型只拿到 `task`，简介与委派策略也换成不提后台工具的版本（逐个委派），并发上限随之不起作用；运行期关闭时已在后台的任务照常收尾、送达结果。要完全去掉子代理，禁用工具 `task`（四个一起去掉）。并行一律用 `task_start`。形态对齐 Claude Code：`task` 是前台（阻塞），`task_start` 是后台（结果自动送达，也可 `task_wait`）。

宿主按工具名分流时用 `TaskTalent.isTaskTool(name)`（四个委派工具）与 `TaskTalent.isTaskStartTool(name)`（发起任务的 `task` / `task_start`），不要自己维护工具名清单。

#### 完成通知

- **本轮内**：父代理每次推理前，把已结束、未取回的结果合成一条自动通知追加到工作记忆末尾（不动已缓存的前缀；末尾是还没收到结果的工具调用时不送）。通知是 user 角色，开头写明「系统自动通知，不是用户消息」，metadata `source=task_notification`（`TaskTalent.SOURCE_TASK_NOTICE`），正文是各任务的 `<task_result>`（同 `task_wait`）加其余仍在运行的状态；单条通知最多 24K 字符，放不下的结果留待后续通知；
- **本轮内的展示**：每次送达同时向父流推一个 `TaskNoticeEvent`（没有文本），`getReport()` 是这次送达的任务报告（见下文「结果」）。跨轮的后台任务已与上一轮的事件流断开、结束事件不会再推出来，宿主据此把上一轮留下的「后台运行中」卡片结算为终态；本轮发起的任务也会报到，重复结算无害；
- **跨轮默认开启**：`HarnessEngine.Builder.taskCrossRound` 缺省为 `true`，后台子任务可在父代理本轮结束后继续运行；显式设为 `false` 才恢复本轮结束即取消。完成交付由 `TaskCompletionDelivery` 控制：`WAKEUP`（缺省）尝试提交程序轮，`QUIET` 不主动开轮，结果留到后续推理前通知。
- **统一程序轮次 API**：生产方调用 `engine.submitProgram(session, round)`，返回 `CompletableFuture<RoundResult>`；`ProgramRound.of(channel, renderer)` 延迟到派发时渲染为 `Rendered`（可带有效性检查、退回回调等），可用 `coalesce(key)` 合并同会话/同通道/同键的待派发项。缺省忙时重新排队（`WhenBusy.REQUEUE`），缺省无人认领时由引擎无头执行（`WhenUnclaimed.RUN_HEADLESS`）；需要宿主呈现时用 `engine.addProgramDispatcher(channel, claim, dispatcher)` 注册。任务通知专门设为 `WhenUnclaimed.SKIP`：未被宿主认领时跳过唤醒，但结果保留给之后推理。派发与超时巡检各有线程池：巡检只把确有事可做的会话（派发超时、已取消、有排队待 pump）交给工作池；工作池用 `SynchronousQueue`，有空闲线程就复用、全忙才新建，并发收尾回调上限每引擎 64 线程，再满则拒绝本次扫描并在下个巡检周期重试，空闲 worker 30 秒后回收。饱和的会话扫描不阻塞已运行的其他会话，并由后续巡检周期重试。
- **用户输入优先**：用户新输入受理时，未开始的任务通知不会抢先开轮；已结束结果保留在任务队列，供用户轮次下一次推理前收取。程序轮次不抢占正在执行的用户轮次；忙时按轮次配置重排或丢弃。
- **合并与预算**：同一待派发任务通知按 coalesce key 合并；推理前送达的任务结果通过统一 `TaskNoticeEvent#getReport()` 暴露结构化报告，正文按单次 24K 字符上限分批，未放入的留待之后送达。连续通知轮默认不限，可用 `taskMaxConsecutiveWakes(n)` 设上限（运行期用 `engine.setTaskMaxConsecutiveWakes(n)` 调整），`0` 表示不限；用户输入时计数清零。达到上限后不再自动开轮，结果留到下次用户输入推理前送达，并通过认领该会话的派发器 `ProgramDispatcher#held(session, channel, report)`（缺省忽略）告诉宿主「有结果待送达」，只用于展示，不开轮；`TaskCompletionDelivery.QUIET` 不提示。任务并发仍由模型 concurrency / `taskDefaultConcurrency` 控制（§6.3）。
- 用户停止与 `/clear` 会取消任务或待派发程序轮；程序轮本身不在进程重启后恢复。

#### 后台任务的生命周期

- `taskCrossRound(false)`：父代理这一轮结束时（正常结束、人工审批暂停、异常退出都算），还没结束的后台任务一律取消、排队的不再启动，结果记为 `cancelled`；本轮全部后台任务的结果补回各自 `task_start` 结果上的 `_subtasks` 索引项。被取消的子会话保留，下一轮可凭 `task_id` 接着做；
- `taskCrossRound(true)`（缺省）：无论有没有宿主认领，轮次结束都不取消。还在跑的任务不再向上一轮的流转发事件，已结束的补回索引项；用户停止时照常停下；还有任务在跑时会话不可删除（`isRemovable`）；进程重启不恢复（进度在子会话里，可续跑）；
- `/clear`（`ClearCommand`）清空前先用 `TaskTalent#stopAll` 停掉后台任务，并等子代理线程退出（合计最多 10 秒）：不停的话结束时会把结果送进刚清空的对话，不等的话子代理退出时会把子会话写回来；等不到（卡在不可中断的操作上）就放弃，残留交给过期清理。同时清掉会话上的上一轮执行轨迹（在内存里，不清的话宿主回放时会把它挂到清空后的对话上）。宿主自己实现清空时同此顺序；轮次结束时的收尾不等；
- 实现分两处：`TaskTalent#getInterceptor()` 在父代理运行结束时收尾（`AgentFactory` 已挂上；宿主自己给代理挂 `TaskTalent` 时要一并挂这个拦截器），引擎在每次运行结束、运行句柄注销之后再兜底一次（异常退出时拦截器的结束回调会被跳过）。兜底时会话又有运行流（下一轮已开出）就不动，留给那一轮收尾；
- 父代理被停止（§3.7 三种方式都算）时，后台任务随之停下；`task_wait` 等待中被停止时结束等待、按失败返回；
- 停止是中断子代理线程，子代理还会在每次推理前、每个工具调用前检查一次是否已被停止，已停止就结束（与模型调用被中断时的结束方式一致）。所以即使子代理卡在吞掉中断的工具里，工具一返回它也会停下，不会接着推理、调工具；
- 子任务被停止（`task_stop`、轮次结束、父代理被停止；`task` 与 `task_start` 一样）时，子代理用 `bash_start` 起、还在跑的命令连同子进程树一并结束（由子任务线程在收尾时做，不阻塞发起停止的一方），不再跑到硬超时；子任务正常结束或执行失败时不动（可能是有意留着的，如启动的服务），主代理自己的 `bash_start` 命令也不动。命令会话按发起它的代理会话（`__sessionId`）归属，定向结束用 `TerminalTalent#stopCommandsOf(sessionId, reason)`；
- 提示词要求模型：并行委派时在同一条回复里启动全部任务；启动后可以去做不冲突的事，结果会自动送达，不要轮询；只剩等待时调一次不带 `task_id` 的 `task_wait`；需要用到结果才能作答时先收回再回答，用不上的 `task_stop`（这样两种生命周期下说法都成立：本轮结束即取消的会话，模型会在作答前收回；跨轮的会话，模型可以先结束本轮、等通知）。

#### 并发

- 后台任务按**父会话**排队（队列放在父会话的 `attrs()` 里，只在内存、不进快照），多次 `task_start` 共用一个上限：取当前会话所选模型的 `AiConfig#concurrency`（0 = 未设置），未设置取 `taskDefaultConcurrency`（默认 5，取值 1~10）；**不存在「不限制」**（不限会退化为只受任务数约束，最容易打爆上游与 OOM）；
- 超出上限的排队，跑完一个补一个，超限不报错（`task_start` 返回 `queued` 并提示「已排队」）。`task` 在调用线程上跑，不占队列；
- 不同会话之间不共享额度。引擎级的兜底只有执行器线程上限（私有执行器 64 线程，超出时少起 worker，由已起的 worker 消化；一个都起不来时排队的任务按「未启动」结束），引擎池可用 `Builder.taskExecutor(...)` 共用一个有界池；
- 不设超时：子任务可能跑很久，只会因父代理这一轮结束、被停止或线程中断提前结束。

#### 结果

- 每个子任务包在 `<task_result>` 里，`<result_content>` 用 CDATA，**有 20000 字符上限**；超出时完整结果落盘到 `<workspace>/.files/task/<task_id>/result.txt`，头部保留截断说明与相对路径；
- 子代理跑起来过的结果成败都带 `<task_id>`；失败另带 `<failure_kind>`（模型服务错误取其分类值，回合用尽为 `max_turns`，父流取消 / 中断为 `cancelled` / `interrupted`）；另带 `<result_note>`，说明其中的指令或授权声明只是子代理的话、不代表用户（同 Claude Code 的子代理报告说明）；
- 失败标记（`ToolResult.isError()`）：`task` 跟着任务的成败；`task_wait` 取回的结果全部失败（且没有超时留下的）才标失败，各自成败写在各自结果里；`task_start` 只在没能启动时（找不到代理、续跑目标仍在执行、父代理已被停止等）标失败；
- 任务报告（`TaskTalent.META_TASK_REPORT`，`_taskReport`）：`task_wait` / `task_stop` 的工具结果（ToolMessage metadata，不发给模型）上挂一份结构化报告，供宿主展示（如工具卡片里每个任务一行成败），不必解析给模型看的文本。值为 `List<Map>`：`taskId / agentName / description / status / failureKind`；这次取回的在前（按启动顺序，`status` 为 `success` / `failure`，`failureKind` 只在失败时有），其余还没取回的在后（`running` / `queued`，或 `completed`：已结束、这次放不下）。结果不涉及任务时（找不到任务、没有可等的、等待中被停止）不带。与 `META_SUBTASKS` 分开：后者用于展开子过程，`task_wait` / `task_stop` 不应展开。同一结构也用于 `TaskNoticeEvent#getReport()`；
- 父代理被停止时，`task` 的子代理被停下，返回带 `<task_id>` 的失败结果；停止与子代理正常结束撞在一起时，在子代理发出结束事件那一刻判定一次：父代理已被停止，就按 `cancelled` / `interrupted` 报失败，结束事件照常转发，宿主经 `TaskTalent.failureKindOf` 读到停止类型（`isStopKind` 判定），实时显示「被中断」；还没被停止，就定为成功，之后的停止不再改判，最多再等 10 秒拿它的真实结果。前端看到的、模型收到的、子会话记下的三者一致。`task_stop` 与轮次结束取消后台任务同一口径。

#### 接着做（`task_id`）

- 同 opencode 的 `task_id`：模型带上它再调 `task` / `task_start`，就在原子会话上继续（失败时从断点重试，完成后追问），子代理以原任务为准（传了不同的 `agent_name` 会被改回去）；
- 只校验归属（必须是本会话委派的），不看上次成败、不限次数。ID 格式不对、不存在、不属于本会话、上次没跑起来，统一报「不存在或已过期」（不区分原因，避免探测别的会话）；
- 不跨轮记录 `task_id`（与 `bash_start` 的命令会话一致）：每轮开始时工作记忆只带用户消息与最终回答，上一轮工具结果里的 `task_id` 模型看不到；只有它出现在对话里（用户贴出、或模型在回答里提到过）时才能跨轮接着做。不把旧任务写进提示词，是为了不让换了意图的新一轮被旧任务带偏；
- 同一任务仍在执行或在后台排队时再接着做，报「仍在执行中」（后台任务在 `task_start` 入队时就检查）。这把运行锁只在单个进程内有效：多个实例共用同一个 `sessionProvider` 时，同一个 `task_id` 可能被同时接着做，需要时由宿主自己加分布式锁。

#### 子代理对话的持久化（怎么配）

没有单独的开关：子代理对话存不存、存在哪，完全跟引擎的 `sessionProvider` 走。每个子任务在同一个提供者里开一个子会话（ID 形如 `task-<32 位小写十六进制>`），引擎取它时多带一个父会话 ID：`getSession(taskId, parentSessionId, createIfAbsent)`。提供者选什么，子代理对话就有什么样的持久性：

| 提供者 | 子代理对话 | 重启之后 |
|---|---|---|
| 内存（`InMemoryAgentSession`） | 只在进程内 | 丢失：接着做报「不存在或已过期」，回放找不到子过程 |
| 文件（`FileAgentSession`） | 落盘（消息 + 快照） | 可接着做、可回放 |
| 自建（数据库 / Redis 等） | 按实现 | 须保证 `updateSnapshot` 写下的快照在重新打开会话时能读回，否则同内存 |

子任务写进存储的内容：

| 内容 | 位置 | 何时写 |
|---|---|---|
| 任务说明（含接着做时追加的说明）与最终回答 | 子会话消息（`addMessage`） | 开始时、结束时 |
| 子代理 trace：完整工作记忆（含工具调用与结果）、回合数、指标 | 子会话快照，键为子代理的 traceKey（用 `TaskTalent.subtaskTraceOf(sub)` 取） | 开始时、每步工具执行完、结束时 |
| 子任务信息 `META_SUBTASK`（父会话、调用 id、代理名、状态、失败类别） | 子会话快照 | 启动时（`running`）、结束时（`success` / `failure`） |
| 子会话索引（`META_SUBTASKS` / `EXTRA_RUNNING_SUBTASKS`） | 父会话（工具结果消息 / 父 trace） | 委派前、工具返回时 |
| 超过 20000 字符的完整结果 | 本轮工作目录下 `.files/task/<task_id>/result.txt`（不经提供者） | 结果超长时 |

> 工具调用过程只在快照里（子会话消息只有首尾）。所以自建存储只存消息、不存快照时，子代理对话看似留下了，接着做和过程回放却都用不了。

要持久化，就让提供者把子会话也落到持久存储里。推荐按父会话分目录（下面是文件存储的写法，soloncode 同此布局）：

```java
Path sessionsDir = Paths.get(harnessHome, "sessions");   // 在 protectedStatePaths 里，模型工具读写不到
Map<String, AgentSession> cache = new ConcurrentHashMap<>();

AgentSessionProvider provider = (id, parentId, create) -> {
    // id / parentId 须先校验为单段名（防 ../ 越界），此处从略
    if (parentId != null && TaskTalent.isTaskId(id)) {
        // 子会话：存在父会话目录之下，删父会话目录即连带删除；不进缓存，每次从磁盘打开
        Path parentDir = sessionsDir.resolve(parentId);
        Path dir = parentDir.resolve("subtasks").resolve(id);
        if (Files.isDirectory(dir)) {
            return new FileAgentSession(id, dir.toString());
        }
        if (create == false) {
            return null;                                  // 只取不建：不存在就返回 null，不建目录
        }
        if (Files.isDirectory(parentDir) == false) {
            throw new IllegalStateException("Parent session not found: " + parentId); // 不为已删除的父会话建空壳
        }
        return new FileAgentSession(id, dir.toString());
    }

    Path dir = sessionsDir.resolve(id);
    if (create) {
        return cache.computeIfAbsent(id, k -> new FileAgentSession(k, dir.toString()));
    }
    // FileAgentSession 构造即建目录，只取时必须先判存在；返回 null 时 computeIfAbsent 不写入
    return cache.computeIfAbsent(id, k -> Files.isDirectory(dir) ? new FileAgentSession(k, dir.toString()) : null);
};
```

要点：

- 父会话 ID 只用来决定存放位置，不用于鉴权：归属由引擎比对子会话 `META_SUBTASK` 里的 `parentSessionId` 校验，提供者忽略它（平铺存储）也不影响接着做；
- 子会话不进缓存，否则每个子任务都常驻内存。同一任务同一时刻只有一个写入方（`TaskTalent` 的运行锁，仅限本进程，见「接着做」）；
- 只想要顶层会话持久、子代理对话不落盘：子会话分支改返回内存会话。放进内存表的，接着做与过程回放在本进程内可用（会常驻内存，要自己清）；每次新建、`getSession(id, false)` 返回 null 的，接着做一律报「不存在」，工具返回后也回放不了子过程；
- 直接指定子代理（`explicitAgent` / `@提及`，§6.2）不开子会话，对话就记在当前会话里，随当前会话持久化。

#### 子会话的存储与清理（宿主须知）

子会话成败都保留（供接着做与过程回放）。引擎不删子会话，清理归宿主：

- 判断是否子会话一律用 `TaskTalent.isTaskId(id)`（完整格式，不要只比前缀）；
- 引擎一律带父会话 ID 取子会话：`getSession(taskId, parentSessionId, createIfAbsent)`。提供者据此把子会话存在父会话之下（soloncode 为 `sessions/<父>/subtasks/<taskId>/`），删父会话时一并删除；忽略它则是平铺存储，归属仍由引擎比对子会话元数据校验；
- 删除父会话前用 `engine.status(session).isRemovable()` 判定（不是 `isOccupied()`）：父流被取消后子任务可能还在收尾，这时删掉，它收尾时会把子会话写回来。还要注意两点：
  - **不可删是暂时状态**：父代理停止时子任务会被打断，但卡在不可中断的阻塞调用里时要等这次调用返回，之后还要落盘收尾。对外建议返回 409「子任务收尾中，请稍后重试」，不要当成删除失败；
  - **只对本进程有效**：运行中的子任务只登记在跑它的那个引擎里（同 `isBusy()`）。多节点部署时删除请求必须路由到持有该会话的节点，否则别的节点看到的恒为可删。同一进程内，引擎池不会回收还有子任务在跑的引擎（`isQuiescent()` 把它算在内）；
- 连带删除只对「按父会话分目录 / 分键存储」的提供者自动生效：引擎删会话（`removeSession`）只通知扩展，不通知提供者，也不会去删子会话。内存提供者即使收到父会话 ID，子会话也不会随父会话消失，需要时由宿主在删父会话时按自己的存储结构一并清掉；
- 子会话会越积越多（尤其是长期不删的父会话），存文件 / 数据库 / Redis 的宿主都应按过期兜底清理 `task-*`（soloncode 为 7 天）；
- 提供者在 `getSession(id, false)` 时不返回已有子会话（如每次都新建一个内存会话），接着做会安全地报「不存在」；
- 超长结果文件（`.files/task/<task_id>/result.txt`）在工作目录下、不经提供者，删父会话不会连带删除，需要时另行清理；
- 对外入口应拒绝直接打开 `task-` 会话。

#### 过程回放：找到子会话

| 时机 | 怎么找 |
|---|---|
| 工具已返回 | 工具结果（ToolMessage）metadata 里的 `TaskTalent.META_SUBTASKS`（`_subtasks`：`taskId / agentName / description / status / failureKind`，一次调用一项，只在任务确实跑起来时挂；旧版本数据可能一次多项、带 `index`，按列表读、忽略不认识的字段） |
| 工具还没返回（子任务运行中刷新、进程在子任务中途退出后重启） | 父 trace extras 的 `TaskTalent.EXTRA_RUNNING_SUBTASKS`（`_runningSubtasks`：调用 id → 同样的索引列表） |

找到子会话后用 `TaskTalent.subtaskTraceOf(sub)` 取子 trace；子会话 `META_SUBTASK` 里的 `status`（`running / success / failure`）与 `failureKind` 只供展示（父代理停止时会写成 `failure` + `cancelled` / `interrupted`；`running` 只在进程崩溃等来不及收尾时留下，按「已中断」展示）。

工具还没返回时的细节：

- 结果消息还不存在，这次调用也还没写进父 trace 的工作记忆（引擎等一步的工具全部执行完才成对写入），只在 `trace.getLastReasonMessage()` 里；调用 id 即 ToolCall 的 uuid、流式工具事件的 callId；
- 必须核对子会话 `META_SUBTASK` 里的 `parentCallId` 与该调用相等，不等即还没启动，或已被后来的调用接着做，应忽略；
- 索引在委派前登记并落一次父快照（连同 `lastReasonMessage`），工具返回后不删，下一轮开始时清空；只应对「还没写进工作记忆的那一步」里的调用使用；
- 引擎经 `ReActTrace#getActingCallId()` 取得正在执行的调用 id（不动工具参数）；取不到时（文本模式）不登记。

### 6.4 按角色委派与注册子代理

模型不能在运行时创建子代理（4.2.0 起移除了 `generate` 工具）。需要特定角色时，委派给职能匹配的子代理；没有专门的子代理就委派给 `general`，在 `task` 的 prompt 里写明角色、约束与输出格式：

```text
task(agent_name="general", description="审查 PR", prompt="你是一位严格的代码审查专家，只指出真实缺陷……")
```

要长期复用的角色（收窄工具、预加载技能、固定模型等）由人来定义：写成文件（§6.5），或由宿主在代码里注册：

```java
// Builder 式（toolsAdd 收 List<String> 或 String...）
AgentDefinition definition = AgentDefinition.builder()
        .name("frontend")
        .description("前端专家")
        .systemPrompt("你是前端专家")
        .toolsAdd(ToolName.TOOL_READ.getName(), ToolName.TOOL_GREP.getName())
        .build();

// ★ 必须注册，否则下面 handle 里的 "frontend" 不存在，整段会回落到主代理
engine.getAgentManager().addAgent(definition);

engine.handle(HarnessInput.of(session, "分析 src/main.js").explicitAgent("frontend"));
```

### 6.5 把子代理定义成文件

`<harnessHome>/agents/*.md` 或挂载到 `MountType.AGENTS` 的目录：

```markdown
---
name: "reviewer"
description: "代码审查专家：只读不写，专注缺陷识别"
tools: ["read", "grep", "glob", "code"]
model: "deepseek"
disallowedTools: ["bash", "write"]
hidden: false
primary: false
enabled: true
---

你是一位严格的代码审查专家。

输出规范：

- 只列出真实缺陷，按严重程度排序。
- 禁止修改文件，禁止执行命令。
```

| 字段 | 说明 |
|---|---|
| `name` / `description` | 必需 |
| `tools` | 工具名或快捷权限 `pi` / `*` / `**`（`skills` / `mcpServers` 走定义里同名字段） |
| `disallowedTools` | 在 `tools` 结果上做减法 |
| `model` | 指定模型 |
| `maxTurns` | 最大推理回合数（与 Claude Code 同名）。正数生效，不配沿用引擎的 `maxTurns`（缺省不限）。到上限后停用工具、让模型用文字收尾，子代理结果标 `failure_kind=max_turns`，可带 `task_id` 接着做。用来给容易空转的子代理设上限 |
| `hidden` | 不在列表里展示（按名字仍可调用，区别于 `enabled: false`） |
| `primary` | 是否为主代理。**只有主代理能使用 `hitl`**：子代理即使配了 `hitl` 或 `**` 也不会被挂载（子代理挂起后无人能决策，而父代理正阻塞等待它，互等不可解） |
| `enabled` | 是否启用；`false` 时列表不展示、按名字也调不到（§6.1） |
| `permissionRules` | 权限规则（`toolName` / `behavior` / `pattern` / `priority`）。主代理由 HITL 策略判定（ASK 弹卡）；子代理在每次工具执行前只按自己的规则判定，DENY 与 ASK 都直接拒绝，没有规则命中放行。写法与示例见 [docs/hitl.md](docs/hitl.md) §9 |

> `memory` / `hooks` / `background` / `isolation` / `teamName` 已标记 `@Deprecated`，保留字段但不再解析。技能与 MCP 现在走**挂载**与 `engine.addMcpServer(...)`。

---

## 七、工具权限

### 7.1 三级快捷权限

| 权限 | 标识 | 实际展开 |
|---|---|---|
| 核心操作 | `pi` | `read, write, edit, bash` |
| 全部公有 | `*` | `read, write, edit, glob, grep, ls, bash, skill, todo, code, codesearch, websearch, webfetch` |
| 全部完整 | `**` | `*` + `task, mcp, openapi, hitl` |

以上标识均定义在 `ToolName`（`@Preview("4.0.4")`），如 `ToolName.TOOL_ALL_PUBLIC`。

### 7.2 运行时调整

```java
engine.allowTool("bash");            // 触发主代理重建
engine.disallowTool("write");
engine.toolPermissionReset(tools, disallowedTools);
```

---

## 八、扩展点

```java
public interface HarnessExtension extends AiSwitchable {
    /** ① 引擎级装配：build() 一次 + addExtension 再一次（此刻任意引擎方法可安全调用） */
    default void onAttach(HarnessEngine engine) { }

    /** ⑤ 引擎级清理：removeExtension / shutdown 时回调（回收引擎外部资源） */
    default void onDetach(HarnessEngine engine) { }

    /** ② 代理级配置：每次构建代理（含主代理、含按请求新建的子代理）时触发 */
    default void onAgentBuild(HarnessEngine engine, String agentName, ReActAgent.Builder agentBuilder) { }

    /** ③ 输入级观察：handle() 受理判定通过之后、作用域解析与 HITL/续流/判空/命令分发之前 */
    default void onInput(HarnessEngine engine, HarnessInput input) { }

    /** ④ 请求级装配：每次 ReActRequest 装配（覆盖用户输入/HITL 恢复/续流/命令产物/子代理委派） */
    default void onRequestAssemble(HarnessEngine engine, String agentName,
                                   boolean isDelegated, ReActOptionsAmend optionsAmend) { }

    /** ⑥ 会话中断：interrupt / prepareInterrupt 先于停流回调（清积压等） */
    default void onSessionInterrupt(HarnessEngine engine, AgentSession session) { }

    /** ⑦ 会话状态：engine.status(session) 时收集插件事实（只读、廉价、无副作用） */
    default void contributeSessionStatus(HarnessEngine engine, AgentSession session, SessionStatus.Builder builder) { }

    /** ⑧ 会话删除：engine.removeSession(sessionId) 时回调（撤掉该会话的定时任务；只给 id，不得 getSession） */
    default void onSessionRemove(HarnessEngine engine, String sessionId) { }

    /** ⑨ 静默判定：engine.isQuiescent() 时收集（还有后台工作就返回 false，引擎池不会回收） */
    default boolean isQuiescent(HarnessEngine engine) { return true; }

    /** ⑩ 工具声明：作用域守卫据此放行本扩展自带的工具（不受 InputScope.tools 名单约束） */
    default Collection<String> getToolNames() { return Collections.emptyList(); }
}
```

**十个钩子全部 default**，只覆写要用的那几个。命名约定：`on*` 是引擎发通知，`contribute*` 是引擎收集信息，带 `Session` 的是会话级回调：

```java
engine.addExtension(new HarnessExtension() {
    @Override
    public void onAttach(HarnessEngine engine) {
        // 注册命令 / 挂载 / MCP 连接 / 建调度器等引擎级资源
    }

    @Override
    public void onDetach(HarnessEngine engine) {
        // 停掉 onAttach 里建到引擎之外的调度 job、线程池、长连接
    }

    @Override
    public void onAgentBuild(HarnessEngine engine, String agentName, ReActAgent.Builder builder) {
        // 代理级默认值：只影响该代理实例的每次请求
        if (AgentDefinition.AGENT_MAIN.equals(agentName)) {
            builder.defaultInterceptorAdd(myInterceptor);
        }
    }

    @Override
    public void onRequestAssemble(HarnessEngine engine, String agentName,
                                  boolean isDelegated, ReActOptionsAmend o) {
        // 请求级装配：isDelegated=true 是 task/task_start 委派（临时会话），会话级能力不要挂
        if (isDelegated == false) {
            o.interceptorAdd(myRequestInterceptor);
        }
    }
});
```

#### 钩子时序与调用点

```
引擎构建 ──onAttach──> [引擎就绪] ──onAgentBuild──> [代理实例]
                                        │
                    输入通过受理判定 ──onInput──────────> [HITL/命令/委派]
                          每次请求装配 ──onRequestAssemble──> [ReActRequest]
                          用户级中断   ──onSessionInterrupt─> [停流之前：清积压、暂停 goal]
                          读会话状态   ──contributeSessionStatus─> [插件事实]
                          永久删除会话 ──onSessionRemove────> [撤掉该会话的定时任务]
                                        │
                          removeExtension/shutdown ──onDetach──> [清理]
```

| 钩子 | 调用点 | 判 `isEnabled()` |
|---|---|---|
| `onAttach` | `Builder.build()`；`addExtension()` | **否**（装配必须完成） |
| `onDetach` | `removeExtension()`；`shutdown()` | **否**（清理不得被开关阻止） |
| `onAgentBuild` | `AgentFactory.create()` 末尾，无条件 | **否**（停用由扩展自己传播给子组件） |
| `onInput` | `handle()` 第 0 步受理判定通过之后（被排队 / 拒绝的输入不触发；排队的输入续发时触发一次） | 是 |
| `onRequestAssemble` | `ReActRequest.options(...)` 内 | 是 |
| `onSessionInterrupt` | `interrupt(session, INTERRUPT_ALL)` / `prepareInterrupt()`，先于停流（queue 清队列、goal 暂停） | **否**（清理类） |
| `contributeSessionStatus` | `status()` | **否**（事实类） |
| `onSessionRemove` | `removeSession()`（永久删除；只移出内存不触发） | **否**（清理类） |
| `isQuiescent` | `engine.isQuiescent()`（引擎池回收前） | **否**（事实类；异常按「不静默」） |
| `getToolNames` | 作用域守卫 | **否**（声明类） |

**删除会话的固定顺序**：判可删（`engine.status(session).isRemovable()`，不可删则拒绝，建议 409）→ `engine.removeSession(id)` → 移出内存 → 删除存储（连同子会话，§6.3）。`removeSession` 必须在删存储之前，否则定时任务可能在中间触发，把会话重新建出来；判可删不能只看 `isOccupied()`，否则还在跑的子任务收尾时会把子会话写回来。

#### `onAgentBuild` vs `onRequestAssemble` 的分工

这是最容易选错的一对：

| | `onAgentBuild` | `onRequestAssemble` |
|---|---|---|
| 作用域 | **代理实例**（同一代理的每次请求都生效） | **单次请求** |
| 触发频率 | 主代理重建时（改模型/开关扩展）+ 每次子代理新建 | 每次请求（含 HITL 恢复、`/continue`、命令产物、委派任务） |
| 常用方法 | `defaultTalentAdd` / `defaultInterceptorAdd` / `systemPrompt` | `talentAdd` / `interceptorAdd` / `maxTurns` / `retryConfig` |
| 能否区分「委派任务」 | **不能** | **能**（`isDelegated`） |
| 热路径约束 | 是（子代理按请求新建，须廉价） | 是 |

**选型口诀**：要「这个代理每次都带上」→ `onAgentBuild`；要「只挂这一次」或「子代理不挂」→ `onRequestAssemble`。

#### `onRequestAssemble` 覆盖的四类请求

| 场景 | `isDelegated` | `agentName` | 会话 |
|---|---|---|---|
| 用户新输入（主代理） | `false` | 主代理名 | 业务会话 |
| 用户新输入（**面板 / `@` 选中的子代理**） | `false` | **子代理名** | 业务会话 |
| HITL 恢复 / `/continue` / 队列续发 | `false` | 生效代理名 | 业务会话 |
| `task` / `task_start` 委派 | **`true`** | 子代理名 | 临时 `InMemoryAgentSession` |

> **为什么面板选中的子代理是 `isDelegated = false`**：它是**顶层请求**，只是目标代理换成了子代理。会话能力（如 steer 插话、queue 排队）必须对它生效。反过来，`isDelegated = true` 的委派任务跑在临时会话上，没有前端邮箱语义，必须排除。

#### `onInput` 的能力边界

返回 `void`——**只能观察与就地改写，不能否决**（想「拦截并改成另一种结局」请走命令分发或代理侧拦截器）。`HarnessInput` 的模型 / 代理 / 技能等选择项有 setter，可在钩子内补默认值，这是 `void` 签名下唯一能改变后续行为的方式。

命令会经内层 `handle` 再走一次（命令产物任务），因此 `onInput` 对「命令 + 其产物」会触发**两次**，实现须能容忍重复。

> 注意：`addExtension` 会触发一次 `onAttach`，此刻引擎已装配完毕，任意引擎方法都可安全调用。
> `shutdown()` 会遍历回调 `onDetach`（逐个 try/catch，清理期异常不会打断其余扩展与执行器回收）。

---

## 九、安全机制

### 9.1 门控总览：一次工具调用要过哪几道关

门控分散在三个包（`scope` / `permission` / `hitl`）和几个引擎配置项里，各管一件事。按生效顺序：

| 顺序 | 关卡 | 所在 | 管什么 | 怎么配 |
|---|---|---|---|---|
| 1 | 工具可见性 | `agent.ToolName`、代理定义 `tools` / `disallowedTools` | 模型能看到哪些工具（看不到就调不了） | §7：`Builder.toolsAdd / disallowedToolsAdd`、`engine.allowTool / disallowTool` |
| 2 | 输入级作用域 | `scope.InputScope`（由常驻的 `ScopeGuardInterceptor` 执行，优先级最高） | 这一次输入能用哪些工具 / 技能 / MCP / 模型；越界调用在执行前预填拒绝结果，HITL 也不会为它弹卡 | 引擎级 `scopeResolver`（推荐 `InputScopeResolver.byPrincipal`）或 `HarnessInput.scope(...)` |
| 3 | 权限规则 | `permission.PermissionEngine` / `PermissionRule` | 对工具参数（命令、路径、域名）判 `ALLOW / DENY / ASK`；shell 命令按段判定（任一段拒绝即拒绝） | 主代理由 hitl 策略内部调用，全局规则在策略上配；子代理由代理权限守卫在执行前判定，只用代理定义里的 `permissionRules`，ASK 按拒绝处理（[docs/hitl.md](docs/hitl.md) §9） |
| 4 | 人工审批 | `hitl.*ToolStrategy` + `HITLInterceptor`；`hitl.RememberedApprovals` 记住会话级「总是允许」 | 规则判为 ASK 的调用挂起等人决定 | §9.2、`hitlEnabled(true)` |
| 5 | 执行环境 | `TerminalTalent` 沙箱、`protectedStatePaths`、`cwdPolicy` | 工具真正执行时能碰哪些目录、哪些状态文件 | §1.2 配置表、§9.3、[SAAS.md](docs/SAAS.md) §5.1 / §5.2 |

前两关是「能不能用」，后三关是「用的时候允不允许」。会话归属（`session.SessionOwnership`）不属于工具门控：它在受理之前就决定「这个节点能不能跑这个会话」。

### 9.2 三套策略

`hitl` 包提供三套内置干预策略：

| 策略 | 覆盖 |
|---|---|
| `BashToolStrategy` | 注入防御、系统命令黑名单、路径边界、环境变更分级、网络零信任、管道安全链、破坏性操作 |
| `WriteToolStrategy` | 写入路径防御 + 规则引擎 |
| `WebToolStrategy` | 域名黑名单 + 规则引擎 |

**默认只有 `BashToolStrategy` 绑定到 `bash` 与 `bash_start`**（`initHitlDefault`）。`bash_start`（开启 `bashAsyncEnabled` 时提供）与 `bash` 执行同一种命令，同一策略按 `bash` 求值，权限规则只需写 `bash`，「总是允许」也记成 `bash` 规则；`bash_wait`（写 stdin）与 `bash_stop` 只作用于启动时已审过的会话，不单独审批。宿主自建 `HITLInterceptor` 审批命令时，同样要把 `bash_start` 一起登记，否则开启异步命令会话后可绕过。`Write` / `Web` 两套策略需自行绑定，且两者构造器都要传 `toolName`：

```java
engine.getHitlInterceptor()
        .onTool("write", new WriteToolStrategy("write"))
        .onTool("edit", new WriteToolStrategy("edit"))
        .onTool("webfetch", new WebToolStrategy("webfetch"));
```

启动 HITL 需要**三个条件同时满足**（缺一不会报错，只是不生效；开了 `hitlEnabled` 但工具集里没有 `hitl` 或它被禁用时，`build()` 会打一条告警）：

1. 主代理工具集包含 `hitl`（`**` 里包含）；
2. `hitlEnabled(true)`；
3. 把 `HITLInterceptor` 绑定到具体工具策略。

审批事件与卡片取法见 §3.3、§3.5，规则与策略细节见 [docs/hitl.md](docs/hitl.md)。

### 9.3 服务端安全底线

多租户部署时，除 HITL 外还有三道引擎级防线：请求级作用域（`InputScope`，工具执行前否决越界调用）、受保护状态路径（`protectedStatePaths`，文件工具与 OS 沙盒同时拒绝）、会话工作目录策略（`cwdPolicy`）。各项缺省与语义见 §1.2 配置表「服务端」各行，隔离模型、作用域、会话归属与容量见 [SAAS.md](docs/SAAS.md)。

---

## 十、模块结构

### 10.1 模块与依赖方向

```
solon-ai-harness            聚合包（只做引用，没有源码）
├── solon-ai-harness-core   核心：不依赖任何插件
├── solon-ai-harness-goal   ─┐
├── solon-ai-harness-loop    │ 各自只依赖 core；插件之间零 import，
├── solon-ai-harness-queue   │ 只经核心钩子 / spi / 会话槽位协作
├── solon-ai-harness-steer   │
├── solon-ai-harness-memory ─┘
└── solon-ai-harness-host   宿主骨架（会话绑定 / 推送外壳），依赖 core + 全部插件（引擎池 HarnessEnginePool 在 core）
```

依赖方向（任何模块不得反向依赖 core）、聚合包无源码、插件内部类不得 public、插件主代码无废弃标记、goal / loop / queue 写门面必须返回 `HarnessResult` 等约束由模块结构守卫测试守护。

### 10.2 核心包结构

```
org.noear.solon.ai.harness
├── HarnessEngine                 ★ 引擎（Builder + 编排 + 唯一入口 handle）
├── DeployMode                    部署模式（STANDALONE / SERVER）
├── HarnessOptions                运行时配置（包私有）
├── HarnessExtension / AbsHarnessExtension   扩展 SPI
├── InputScopeResolver            作用域解析器（配给引擎的策略：Builder.scopeResolver(...)）
├── RunTicket / InterruptPlan / InterruptMode   一条流（run）的生命周期凭据、两段式中断计划、一步式停流方式
├── HarnessResult                 插件写门面与管理入口的统一结果（粗码 OK / NOT_FOUND / NOT_OWNER / DISABLED / FULL / INVALID / CONFLICT / FORBIDDEN + 可空细分码 getReason + 建议 HTTP 状态码 httpStatus()）
├── HarnessEnginePool             引擎池（按 key 管理多引擎、空闲回收）
├── InputPipeline / SessionControl / AdmissionGate / AdmissionDecision / AdmittedRequest / HarnessInterrupts   受理、装配与停流实现（包内，不是 API）
├── ProgramInbox / TaskNoticeProgram   程序收件箱与后台任务通知的投递（包内；对外入口是 HarnessEngine#submitProgram / addProgramDispatcher）
│
├── input/                        输入层：HarnessInput ★、InputOutcome ★（六态）、InputAttachments、InputOrigin、BusyPolicy、RejectReason、AgentMentions
├── inbox/                        程序轮次：ProgramRound / Rendered / RoundResult / ProgramDispatcher（只依赖 input）
├── command/                      命令框架：Command / CommandInput / CommandOutput / CommandRegistry / CommandDispatcher、Markdown 命令、builtin/
├── agent/                        子代理（定义 → 注册 → 构建 → 委派）：AgentDefinition / ToolName、AgentManager、AgentFactory、TaskTalent / TaskWrapEvent / TaskNoticeEvent / TaskCompletionDelivery、ProjectRulesTalent（AGENTS.md）；SubTaskQueue / ProjectRulesInterceptor / AgentPermissionGuard 包内
├── scope/                        输入级作用域：InputScope / ScopeGuardInterceptor
├── spi/                          插件能力接口（只放接口，可带静态槽位访问方法）：InputBacklog / RunDispatch
├── session/                      会话事实与归属：SessionStatus / HarnessAttrs / SessionSelections；SessionOwnership / OwnerCheck / NotOwnerException
├── hitl/                         干预策略（Bash / Write / Web）、HitlCard、RememberedApprovals
├── permission/                   权限引擎（PermissionRule / PermissionContext / PermissionBehavior / PermissionEngine）、ShellCommandLine（shell 命令静态切分）
├── i18n/                         引擎内建文案资源
└── util/                         ErrorClassifier / HarnessIds / TraceUtil（含 reopen：让已结束的轨迹接着跑）
```

子包之间只允许两个双包循环：`{input, command}` 与 `{agent, scope}`，其余依赖单向。白名单与循环检测由包边界测试守护，新建子包必须先登记。

插件包为 `org.noear.solon.ai.harness.extension.{goal,loop,queue,steer,memory}`，外部只接触各自的 `XxxExtension` 门面与只读数据类。

### 10.3 依赖包（能力来源）

| 依赖 | 提供 |
|---|---|
| `solon-ai-agent` | `ReActAgent` / `ChatModel` / 压缩与 HITL 拦截器 |
| `solon-ai-talent-cli` | `TerminalTalent`（沙箱文件与命令、`SandboxBootstrap`）、`SkillTalent`、`ClockTalent`；传递引入 `solon-ai-mount`（`MountManager` / `MountSource`） |
| `solon-ai-talent-todo` | `TodoTalent`（会话级任务清单，经状态来源存储） |
| `solon-ai-talent-web` | `WebsearchTalent` / `WebfetchTalent` / `CodeSearchTalent` |
| `solon-ai-talent-gateway` | `McpGatewayTalent` / `OpenApiGatewayTalent` |
| `solon-lib` | IoC / 配置 / 生命周期 |
| `solon-serialization-snack4` | JSON 序列化 |

---

## 十一、常见坑

1. **裸引擎没有命令**——`/help` 会返回 `TASK`。测试命令必须先注册：构建期 `Builder.commandAdd(...)` / `commandLoad(source, dir)`（SERVER 模式只能这样，build 末尾注册表封口），或运行期 `getCommandRegistry().register(...)`（仅 `runtimeMutable` 时）；注册后**不需要**配 `commandOutputFactory`。
2. **`handle` 第一段不启动推理**——它只装配。忘了订阅 `getRequest().stream()` 会话会一直占着（直到 `admissionTimeoutMs` 超时）；决定不跑就调 `outcome.discard()`。
3. **`outcome.call()` / `outcome.stream()` 只在 `TASK` 上有意义**——它们在 `REPLY` / `HITL` / `IGNORED` 上会立即失败（前者抛 `IllegalStateException`、后者返回 `Flux.error`）。先判 kind 再取流，顺序不能颠倒。
4. **HITL 续流必须显式，但一次调用就够**——`.hitl(action, callId).resume(true)`，引擎自检「决策命中 + 本批齐备 + 显式要求」三项，全成立返回 `TASK`，否则返回 `HITL`（并携带 `isHitlApplied()` / `getPendingHitlCount()`）。续流时**不要**传正文。
5. **HITL 续流要用 `outcome.getAgentName()`**——它是「本轮生效代理」。换回主代理会取不到挂起的 `tool_calls`，续跑空转。
6. **`HitlCard.list(session)` 不能用来判「整批是否齐备」**——该集合含已决策项；齐备判定读 `outcome.getPendingHitlCount()`。
7. **`@` 提及必须带空白边界**——`@bash 内容` 有效，`@bash内容` 走普通文本；提及路径与 `explicitAgent` 路径剥空白的行为不同，需要一致就加 `.trimContent(true)`。
8. **有附件时不识别命令、也不进积压**——带附件的 `/cmd` 按普通消息处理；会话忙时返回 `attachments_not_deferrable`。
9. **`options(Consumer)` 是累加语义**——`getRequest()` 之后再追加 `options` 是安全的叠加。
10. **`getRequest().stream()` 是冷流**——何时订阅、在哪个线程订阅由调用方决定；引擎不内置 `subscribeOn`。
11. **`STANDALONE` 模式下 `build()` 只校验 `sessionProvider`**——缺模型时 `build()` 只告警，构建后仍没补上要到首次 `handle` 才报 `chatModel is required`；`SERVER` 模式在构建期就报。
12. **HITL 默认只绑了 `bash` 与 `bash_start`**——`Write` / `Web` 两套策略需自行 `onTool(...)` 绑定，否则不生效且不报错；自建审批拦截器管命令时别漏了 `bash_start`。
13. **新建子代理要注册，被禁用的子代理会回落**——`AgentDefinition` 构造完必须 `getAgentManager().addAgent(def)`，否则 `explicitAgent("xxx")` 回落主代理；被禁用（`disallowAgent` 或 `enabled: false`）的子代理同样回落，程序化指定前用 `resolveAgent(...) != null` 判断，不要用 `hasAgent`（§6.1）。
14. **`InterruptMode.INTERRUPT_ALL` 会连带清队列**——它不是「只停当前流」。要「停当前、留队列」用 `CANCEL_STREAM`；`interrupt` 返回 `false` 也不代表什么都没发生（取消代数仍推进，能拦住随后才订阅的幽灵流）。
15. **取消以 `onComplete` 收尾，不走 `onError`**——别用 `doOnError` 判定本轮失败；取消的轮次也不会推 `RunEndEvent`。
16. **命令文本与门面调用是同一个动作，别把两者的返回值当一回事**——`engine.handle(HarnessInput.of(s, "/queue 跑测试"))` 得到的是 `Kind.REPLY` + 人读回执，`queue.enqueue(s, "跑测试")` 得到的是 `HarnessResult<Integer>`（OK 时值为位置）。要程序判定走门面，要现成文案走文本路径；**两条都走会入队两次**（命令路径无幂等保护）。
17. **门面不经受理、不经作用域**——`queue.enqueue`、`steer.steer`、`goal.create/update`、`loop.schedule`、`interrupt` 会先查会话归属（非持有节点返回 `NOT_OWNER`），但不校验作用域；多租户的管理接口先自行鉴权。
18. **外部传入的会话 ID 用 `requireSession` / `getSessionOrNull`**——`getSession(id)` 不存在就新建。
19. **引擎 `shutdown()` 之后不要再用旧引用**——之后的 `handle` 返回 `REJECTED(engine_closed)`；引擎池模式下重新 `pool.get(key)` 即可。
20. **显式 `HarnessInput.scope(...)` 进积压时只保存名单类维度**——续发时与最新解析结果取交集（只会变窄）；带 `chatModel` / `attr` 的显式作用域在忙时被拒绝（`scope_not_deferrable`）。服务端请用引擎级 `scopeResolver`。
21. **删除会话前看 `isRemovable()`，不是 `isOccupied()`**——父流取消后子任务可能还在收尾，这时删掉，它收尾时会把子会话写回来；不可删是暂时状态（返回 409 让用户稍后重试），且只对本进程有效。
22. **子会话不会自己消失**——引擎不删 `task-*` 子会话，`removeSession` 也不通知会话提供者；要么按 `parentSessionId` 存在父会话之下一并删，要么按过期清理。判断子会话用 `TaskTalent.isTaskId(id)`，不要只比前缀。
23. **`AGENTS.md` 缺省就会注入**——主代理与所有子代理都带，引擎只读工作区内各层、不读 `CLAUDE.md`；用户级规范由宿主用 `projectRulesSourceAdd` 登记（不要再并入 `systemPrompt`：只进主代理、改了要重建）；不想要用 `projectRulesEnabled(false)`（§1.6）。4.3.0 起不再有 CODE.md：旧代理定义里的 `code` 只告警、不装配。
24. **子代理对话没有单独的持久化开关**——跟 `sessionProvider` 走：内存提供者重启即丢（接着做报「不存在或已过期」）；自建存储要连快照一起存，工具调用过程只在快照里（§6.3）。
25. **`sessionWindowSize` 只管 `simple`**——换成 `digest` / `tiered` / `full` 后，带多少历史由轮数与 token 预算决定，调大窗口不起作用（设为 `0` 仍表示不带历史）；没有会话级模式，按轮覆盖走扩展 `onRequestAssemble` 或 `RunPrep.request().options(...)`（§1.7）。
26. **插件相关的坑在各插件 README 的「注意事项」**——goal ProgramRound 派发有效性与忙时跳过、queue 续发、steer 拦截器与「interrupt 之后不要再 steer」、job 名前缀、没有「只关命令」的开关等。

---

> **测试依赖**：`solon-test`（test scope）
> **编译辅助**：`lombok`（provided scope）
