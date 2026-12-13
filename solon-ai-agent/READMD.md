# Solon AI Agent

**基于 Solon 框架构建的现代化“图驱动”多智能体 (Multi-Agent) 开发框架。**

Solon AI Agent 为企业级智能体应用设计，将 LLM 的推理逻辑转化为可编排、可观测、可治理的工作流图。

## 一、核心特性

### 多层次智能体架构

* 简单智能体 (Simple Agent)：标准 AI 接口封装，支持自定义角色人格与 Profile 档案。
* ReAct 智能体 (ReAct Agent)：基于 Reasoning-Acting 循环，具备强大的自省与自主工具调用能力。
* 团队智能体 (Team Agent)：智能体容器，通过协作协议驱动多专家协同作业。

### 丰富的团队协作协议


| 协议           | 模式    | 协作特征   | 核心价值                   | 最佳应用场景          |
|--------------|-------|--------|------------------------|---------------|
| NONE         | 透明式   | 无预设编排  | 完全的编排自由度，零框架干预         | 外部手绘流程、极高定制化业务 |
| HIERARCHICAL | 层级式   | 中心化决策  | 严格的任务拆解、指派与质量审计        | 复杂项目管理、多级合规审查、强质量管控任务 |
| SEQUENTIAL   | 顺序式   | 线性单向流  | 确定性的状态接力，减少上下文损失       | 翻译->校对->润色流水线、自动化发布流程  |
| SWARM        | 蜂群式   | 动态自组织  | 去中心化的快速接力，响应速度极快       | 智能客服路由、简单的多轮对话接力、高并发任务  |
| A2A          | 对等式   | 点对点移交  | 授权式移交，减少中间层干扰          | 专家咨询接力、技术支持转接、特定领域的垂直深度协作 |
| CONTRACT_NET | 合同网   | 招标投标制  | 通过竞争机制获取任务处理的最佳方案      | 寻找最优解任务、分布式计算分配、多方案择优场景    |
| MARKET_BASED | 市场式   | 经济博弈制  | 基于“算力/Token成本”等资源的最优配置 | 资源敏感型任务、高成本模型与低成本模型的混合调度    |
| BLACKBOARD   | 黑板式   | 共享上下文  | 异步协同，专家根据黑板状态主动介入      | 复杂故障排查、非线性逻辑推理、多源数据融合分析  |



## 二、快速开始


### 1. 添加依赖


```xml
<dependency>
    <groupId>org.noear</groupId>
    <artifactId>solon-ai-agent</artifactId>
    <version>${solon.version}</version>
</dependency>
```


### 2. 构建 ReAct 智能体 (单体)


```java
// 创建智能体构建器
ReActAgent agent = ReActAgent.of(chatModel)
    .name("weather_agent")
    .role("天气查询助手，专业查询全球天气信息")
    .defaultToolAdd(weatherTool)  // 添加天气查询工具
    .defaultInterceptorAdd(new ToolRetryInterceptor())  // 添加工具重试拦截器
    .maxTurns(10)  // 最大推理回合数（缺省 0 = 不限；到上限时停用工具，让模型用文字收尾）
    .build();

// 执行智能体
ReActResponse response = agent.prompt("今天北京的天气如何？")
    .call();
```


### 3. 构建团队智能体 (团队，多专家协同)


```java
// 创建多智能体团队
TeamAgent team = TeamAgent.of(chatModel)
    .name("design_team")
    .role("UI设计开发团队")
    .agentAdd(uiDesignerAgent)     // UI设计师
    .agentAdd(frontendDeveloperAgent)  // 前端开发
    .agentAdd(codeReviewerAgent)    // 代码审核
    .protocol(TeamProtocols.SEQUENTIAL)  // 顺序协作协议
    .finishMarker("[DESIGN_TEAM_FINISH]")
    .build();

// 执行团队协作
TeamResponse result = team.prompt("设计一个用户登录页面，包含表单验证和响应式布局")
    .call();
```


## 三、核心概念


### 档案系统 (Agent Profile)

Profile 是 Agent 的“身份证”，用于结构化地定义智能体的行为边界：

* 动态描述：支持占位符（如 `#{platform}`），根据会话上下文动态渲染 Agent 的职责。
* 能力标记：显式声明智能体擅长的核心能力（Capabilities）及支持的模态（如 Text、Image）。
* 硬性约束：通过 constraintAdd 注入必须遵守的准则（如“严禁使用感叹号”、“回复不超过50字”）。
* 风格定义：统一 Agent 的语言风格（如“极简主义”、“充满亲和力”）。


### 执行轨迹 (Trace)

每一轮思考、每一次决策、每一个 Token 消耗都被完整记录。

* 观测性：trace.getFormattedHistory() 还原 AI 完整思考路径。
* 度量性：内置性能指标（耗时、步数、Token 统计）。


### 会话治理 (Session)

管理智能体的短期与长期记忆，支持不同维度的持久化。：

* InMemoryAgentSession - 快速原型开发（默认）。
* FileAgentSession - 本地文件持久化（消息流 + 快照）。
* RedisAgentSession - 分布式生产环境的状态保持。

新一轮开始时带哪些历史、以什么形态带，由会话历史策略决定（见第六章）。


### 协议 (Protocol)

协议定义智能体间的协作逻辑：

* 构建期 - 定义执行图拓扑结构
* 执行期 - 注入指令、工具和上下文
* 治理期 - 路由决策和异常处理

### 拦截器 (Interceptor)

提供 Agent 运行全生命周期的 AOP 切面：

* ReActInterceptor - 监控思考、行动、观察各个节点。
* TeamInterceptor - 干预团队调度逻辑，如实现 Human-in-the-loop (人工审批)。
* 内置拦截器：循环检测、结果净化、上下文压缩等（循环检测与上下文压缩见第八章）

### 回合上限 (maxTurns)

`maxTurns` 限制单次任务的推理回合数，缺省 `0` 表示不限（失控靠循环检测与宿主停止）。用完上限后再给一个收尾回合：工具定义照常带上（保住提示词缓存前缀），但以 `tool_choice=none` 禁止调用，并在本次请求末尾追加一条收尾提示（不写进工作记忆），让模型用文字总结。模型仍要调用工具时不执行：同一条消息里写了总结就用它作答，没写才以 `Agent error: Maximum turns reached (N).` 结束。

```java
ReActAgent agent = ReActAgent.of(chatModel).maxTurns(30).build();   // 智能体缺省
agent.prompt("...").options(o -> o.maxTurns(10)).call();          // 单次请求覆盖

boolean exhausted = agent.getTrace(session).isMaxTurnsReached(); // 是否用尽回合（不限时恒为 false）
```

> 4.3.0 起移除了 `autoRethink`（达到 80% 回合时自动续航并插入反思提示），`Builder.autoRethink(...)` / `ReActOptionsAmend.autoRethink(...)` 保留为空操作并标记 `@Deprecated`；`maxTurns` 的缺省值由 `8` 改为不限。

## 四、使用示例


### 示例 1：定义具有档案约束的 Agent

```java
SimpleAgent blogger = SimpleAgent.of(chatModel)
    .name("blogger")
    .description("负责 [#{platform}] 平台的文案创作") // 动态占位符
    .profile(p -> p
        .talentAdd("爆款标题制作", "小红书风写作")
        .constraintAdd("必须包含 Emoji", "严禁使用感叹号")
        .style("活泼亲切")
        .metaPut("version", "1.0.2"))
    .build();

// 执行时，描述中的 #{platform} 会自动从 session context 中取值
```


### 示例 2：工具调用智能体

```java
// 创建工具
FunctionTool calculator = new FunctionTool("calculator")
    .title("计算器")
    .description("执行数学计算")
    .stringParamAdd("expression", "数学表达式，如: 2+3*4")
    .doHandle(args -> {
        String expr = args.get("expression").toString();
        // 执行计算逻辑
        return "计算结果: " + eval(expr);
    });

// 创建智能体
ReActAgent mathAgent = ReActAgent.of(chatModel)
    .name("math_assistant")
    .addTool(calculator)
    .systemPrompt(p->p
        .role("你是专业的数学助手")
        .instruction("请帮助用户解决数学问题"))
    .build();
```

### 示例 3：多协议协作


```java
// 创建不同协议的团队
TeamAgent sequentialTeam = TeamAgent.of(chatModel)
    .name("sequential_team")
    .agentAdd(researcher, designer, developer)
    .protocol(TeamProtocols.SEQUENTIAL)  // 顺序执行
    .build();

TeamAgent swarmTeam = TeamAgent.of(chatModel)
    .name("swarm_team")
    .agentAdd(researcher, designer, developer)
    .protocol(TeamProtocols.SWARM)  // 动态接力
    .build();

TeamAgent a2aTeam = TeamAgent.of(chatModel)
    .name("a2a_team")
    .agentAdd(researcher, designer, developer)
    .protocol(TeamProtocols.A2A)  // 对等移交
    .build();
```


### 示例 4：自定义协议

```java
// 自定义协作协议
public class CustomProtocol extends TeamProtocolBase {
    public CustomProtocol(TeamConfig config) {
        super(config);
    }
    
    @Override
    public String name() {
        return "CUSTOM";
    }
    
    @Override
    public void buildGraph(GraphSpec spec) {
        // 自定义执行图
        spec.addStart("start").linkAdd("analysis");
        spec.addActivity("analysis").linkAdd("planning");
        spec.addActivity("planning").linkAdd("execution");
        spec.addActivity("execution").linkAdd("review");
        spec.addActivity("review").linkAdd("end");
        spec.addEnd("end");
    }
    
    @Override
    public void injectSupervisorInstruction(Locale locale, StringBuilder sb) {
        sb.append("\n## 自定义协作协议\n");
        sb.append("1. 按照分析->规划->执行->评审的流程执行\n");
        sb.append("2. 每个阶段必须由专业成员处理\n");
    }
}
```


## 五、集成配置

### 与 Solon 集成


```java
@Configuration
public class AgentConfig {
    @Bean
    public ReActAgent mathAgent(@Autowired ChatModel chatModel) {
        return ReActAgent.of(chatModel)
            .name("math_agent")...
            .build();
    }
    
    @Bean
    public TeamAgent designTeam(@Autowired ChatModel chatModel) {
        return TeamAgent.of(chatModel)
            .name("design_team")...
            .build();
    }
}
```

### 会话存储配置

```java
//简单示意
public class AgentSessoinConfig {
    // 使用 Redis 会话存储
    //@Bean
    public AgentSessionProvider redisSession(RedisClient redisClient) {
        Map<String, AgentSession> map = new ConcurrentHashMap<>();
        return (sessionId, parentId, createIfAbsent) -> createIfAbsent
                ? map.computeIfAbsent(sessionId, k -> new RedisAgentSession(k, redisClient))
                : map.get(sessionId);
    }

    // 使用内存会话存储（默认）
    @Bean
    public AgentSessionProvider inMemorySessoin() {
        Map<String, AgentSession> map = new ConcurrentHashMap<>();
        return (sessionId, parentId, createIfAbsent) -> createIfAbsent
                ? map.computeIfAbsent(sessionId, k -> new InMemoryAgentSession(k))
                : map.get(sessionId);
    }

    public static class Demo {
        @Inject
        AgentSessionProvider sessionProvider;
        @Inject
        ReActAgent reActAgent;

        public String hello() throws Throwable{
            AgentSession session = sessionProvider.getSession("test", null, true);

            return reActAgent.prompt("你好呀!")
                    .session(session)
                    .call()
                    .getContent();
        }
    }
}
```


## 六、会话历史策略

> 4.2.0 新增，标注 `@Preview("4.2.0")`，4.2.x 内可能还有调整。只对 `ReActAgent` 生效。

缺省情况下，新一轮只带往轮的「用户消息 + 最终答复」，上一轮调过哪些工具、看到了什么结果都不带，所以「接着改刚才那个文件」这类追问容易丢上下文。历史策略决定新一轮开始时把会话里的哪些历史、以什么形态交给模型。

本章是概要；四种模式的逐项说明、选型、记录与回放的完整流程、宿主接入与常见问题见 [docs/HistoryMode.md](docs/HistoryMode.md)。

### 6.1 四种内置策略

| 策略 | 往轮回放什么 | 需要记录到 | 适用 |
|---|---|---|---|
| `HistoryPolicies.simple()`（缺省） | 用户消息 + 最终答复，按 `sessionWindowSize` 条数截取（与 `session.getLatestMessages(n)` 同口径：起点退到用户消息） | `FINAL` | 问答类；与旧版本逐字节一致 |
| `HistoryPolicies.digest()` | 最终答复后附一段工具记录（每个工具一行：参数与结果摘要） | `DIGEST` | 想要连续性、又不想多花 token |
| `HistoryPolicies.tiered()` | 最近 3 轮完整、之后 10 轮附工具记录、更早只留结论 | `FULL` | 编码等长会话（推荐） |
| `HistoryPolicies.full()` | 完整的工具调用与结果 | `FULL` | 追问依赖细节，token 充足 |

```java
ReActAgent agent = ReActAgent.of(chatModel)
    .sessionWindowSize(12)                                   // 只对 simple 有效；0 表示所有策略都不带历史
    .historyPolicy(HistoryPolicies.tiered().fullRuns(3).digestRuns(10))
    .build();

// 单次请求覆盖：只对新任务生效，下一轮回到智能体的缺省策略
agent.prompt("接着改刚才那个文件")
    .session(session)
    .options(o -> o.historyPolicy(HistoryPolicies.full()))
    .call();
```

`digest()`、`tiered()`、`full()` 都返回 `TieredHistoryPolicy`（不可变，每个设置方法返回新实例），参数如下：

| 参数 | `digest` / `tiered` / `full` 缺省 | 说明 |
|---|---|---|
| `fullRuns(int)` | `0` / `3` / 全部 | 最近几轮完整回放（`TieredHistoryPolicy.UNLIMITED` 表示全部） |
| `digestRuns(int)` | 全部 / `10` / `0` | 完整回放之后，再往前几轮按「结论 + 工具记录」回放 |
| `maxRuns(int)` | `50` | 最多回放的轮数 |
| `maxTokensPercent(int)` | `30` | 历史最多占压缩阈值的百分比，`[1, 100]` |
| `oldToolResultMaxChars(int)` | `2000` | 超预算时，较早轮次先把单个工具结果截到这个长度；`0` 跳过这一级 |
| `alignStep(int)` | `4` | 分层与丢弃边界每几轮跳动一次，`1` 表示每轮移动 |

所属模式按参数推导，不按创建方式：`full().fullRuns(3)` 就是一个 tiered 策略。

### 6.2 记录：主消息流不变，工具过程另存

一轮记录到什么程度，由这一轮生效策略的 `requiredLevel()` 决定（`HistoryLevel`）：

| 档位 | 记录内容 |
|---|---|
| `FINAL` | 只记最终答复（与旧版本一致） |
| `DIGEST` | 另在最终答复的元数据里附一段工具记录（元数据不会发给模型），任何会话实现都能用 |
| `FULL` | 在 DIGEST 基础上，把完整的工具调用与结果写进会话的旁路日志 `RunJournal` |

所有档位下，会话主消息流的格式都不变（只有用户消息与最终答复），所以回滚到旧版本、`SimpleAgent` / `TeamAgent` 共用会话、界面按主消息流回放，都不受影响。旁路日志由会话实现提供（`AgentSession#getRunJournal()`）：

| 会话实现 | 旁路日志位置 |
|---|---|
| `InMemoryAgentSession` | 内存，随对象回收 |
| `FileAgentSession` | `<dir>/<sessionId>.journal/<runId>.ndjson`，每轮一个文件 |
| `RedisAgentSession` | 每轮一个列表 `<sessionId>:journal:<runId>`，外加索引列表 `<sessionId>:journal:index` |
| 自定义实现 | 缺省返回 null（不支持）：需要 `FULL` 时自动降为 `DIGEST` |

- 三个内置实现的 `clear()` 会连带清空旁路日志。
- 分叉会话时，在复制主消息流之后调 `FileAgentSession.copyRunJournal(srcDir, srcId, dstDir, dstId)` 复制旁路日志；不复制也不会出错，只是分叉出的会话在往轮只能回放到工具记录。
- 记录档位在一轮开始时定下，随轨迹快照保存：HITL 挂起后（哪怕进程重启）恢复执行，仍按原档位继续记录。
- 团队成员（作为 `TeamAgent` 的成员运行）不写会话，只记结论。
- `FULL` 会把工具输出持久化到会话存储里，涉及敏感数据时请评估后再开启。

### 6.3 回放规则

- **按实际记录降级**：每一轮能回放到什么程度，以它当时实际记录的内容为上限（没有旁路日志就回放工具记录，没有工具记录就只回放结论），存量会话无需迁移即可切换策略。
- **只认已完成的轮次**：旁路日志只有在主消息流里有该轮的最终答复时才会被回放，崩溃、中断、回退（删掉了最终答复）留下的孤立日志会被自动忽略。
- **被用户中断的一轮**：宿主停止时补写的收尾答复（如「已停止。」）经 `HistoryRecorder#sealInterrupted` 打上中断标记（元数据 `AgentTrace.META_INTERRUPTED`，正文是中断前已流出的半截文本时另有 `META_PARTIAL`）。加载时不回放取消文案（半截文本与工具记录保留），按实际记录回放该轮已完成的工具过程后，补一条用户消息 `[Request interrupted by user]`；它在组装请求时并进紧跟的用户消息（避免连续两条用户消息被要求角色交替的服务拒绝），不存进会话。所有策略（含 `simple`）都按此处理。
- **清洗**：历史里的助手消息去掉推理内容与方言协议状态；记录时的工具调用风格与当前不同，或用到的工具已不在当前工具集里，这一轮改为文本形式的工具记录；HITL 挂起时写下的占位答复不回放。
- **预算**：历史总量不超过压缩阈值 × `maxTokensPercent`%。压缩阈值与上下文压缩同口径：挂了 `ContextCompressionInterceptor` 时取它的 `getTokenThreshold(model)`（模型上下文长度 × 压缩比例），没挂时按它的缺省口径。超出时从最旧的一块开始逐级降档：完整 → 截断工具结果 → 结论 + 工具记录 → 只留结论 → 丢弃。降完还有余量时（最旧的块丢弃后，又接着降了更新的块），从最近丢弃的块往更旧方向按块补回「只留结论」，放不下即停；`maxRuns` 之外的轮次不补。没超预算时什么都不截断。
- **缓存友好**：边界按 `alignStep` 轮跳动，同一块内的历史前缀只追加不改写，便于命中模型的前缀缓存。
- **加载入口只有一个**：所有策略（含缺省 `simple`）都由智能体在工具就绪后调 `policy.load(ctx)`，放在本轮用户消息之前并打初心标记；智能体不按策略类型分支，包一层 `simple()` 的自定义策略与缺省策略结果一致。此时本轮消息已写入会话，策略按 `ctx.getCurrentRunId()` 排除。
- **容错**：加载出错时告警并退回 `simple`；`simple` 自己出错则本轮不带历史，都不影响本轮执行。续流（HITL 恢复等）不重新加载历史。

### 6.4 持久化模式名与自定义策略

宿主要把「用户选了哪种策略」存进配置或会话时，用 `HistoryMode` 存名字：

```java
String code = HistoryMode.TIERED.code();                       // "tiered"（从简到繁：simple | digest | tiered | full）
HistoryMode mode = HistoryMode.of("Tiered");                    // 不区分大小写；空或无法识别时为缺省的 SIMPLE（不返回 null）
HistoryPolicy policy = HistoryPolicies.of(mode);                // 模式的缺省策略
HistoryMode back = HistoryPolicies.modeOf(policy);              // 内置策略所属的模式（自定义策略返回 null）
```

自定义策略实现 `HistoryPolicy`（必须不可变、线程安全），通常包一层内置策略：

```java
HistoryPolicy base = HistoryPolicies.tiered();
HistoryPolicy custom = new HistoryPolicy() {
    @Override
    public HistoryLevel requiredLevel() {
        return base.requiredLevel();                               // 记录档位转发给内置策略
    }

    @Override
    public List<ChatMessage> load(HistoryLoadContext ctx) {
        List<ChatMessage> list = base.load(ctx);                   // 在内置结果上过滤或补充
        return list;
    }
};
```

`HistoryLoadContext` 提供会话、`sessionWindowSize`、当前工具调用风格、`isToolAvailable(name)`、压缩阈值和本轮 runId。


## 七、国际化（语言）

智能体面向模型和用户的文案（主提示词、团队协议、运行时提示、上下文压缩等）内置中文和英文，不配置时为中文。

```java
// 智能体上配置（Builder）
ReActAgent agent = ReActAgent.of(chatModel).locale(Locale.ENGLISH).build();
TeamAgent team = TeamAgent.of(chatModel).locale(Locale.ENGLISH).build();
SimpleAgent simple = SimpleAgent.of(chatModel).locale(Locale.ENGLISH).build();

// 单次请求指定（优先于智能体配置）
agent.prompt("What's the weather in Beijing today?")
    .options(o -> o.locale(Locale.ENGLISH))
    .call();

// 全局默认语言（智能体、harness、talent 共用）
AgentI18n.setDefaultLocale(Locale.ENGLISH);
```

语言的决定顺序：

```
请求或智能体的 locale > 所在团队的语言（作为团队成员时继承） > 全局默认语言（中文）
```

* 团队成员没有显式设置语言时，继承团队的语言，所以给团队设一次，主管和成员都会切换。
* 语言属于一轮：新任务用智能体配置的语言；续流（如 HITL 审批后继续）沿用原来那一轮的语言，会话从存储重新加载后也一样。
* 自定义协议、Talent 等扩展要按请求语言输出：协议用方法参数里的 `locale`（如上面示例 4 的 `injectSupervisorInstruction(Locale locale, ...)`），Talent 用 `prompt.locale()`，工具方法声明末尾参数 `String __locale`（由框架注入，不进 schema）。
* `finishMarker`、`Thought:` / `Action:` / `Final Answer:`、工具名、JSON 字段名等解析协议不做国际化；工具描述与参数说明只给模型看，也不做国际化。

资源包位置、扩展新语言（如加 `react_ja.yml`）、覆盖个别文案、跨语言识别的标记与测试，见 [docs/I18n.md](docs/I18n.md)。

## 八、循环检测与上下文压缩

### 循环检测（StopLoopInterceptor）

通过滑动窗口监控动作意图，发现连续重复或 A-B-A-B 往复时注入提醒。合法的重复调用（如等待后台任务的长轮询）可以排除：

```java
ReActAgent agent = ReActAgent.of(chatModel)
    .defaultInterceptorAdd(new StopLoopInterceptor(3, 8)            // 重复 3 次即判定，窗口 8
            .excludeTools("task_wait", "bash_wait"))                // 4.3.0：这些工具不参与循环检测
    .build();
```

* 一次推理里的调用全部属于排除工具时，本次推理不计数；部分属于时，只按其余调用计算动作身份。代价是被排除的工具即使真的空转也发现不了，只能靠 `maxTurns` 兜底。
* 运行已被取消或被接管时不再注入循环提醒。

### 上下文压缩（ContextCompressionInterceptor）

每轮推理前检测工作记忆的规模，超过阈值时把较早的消息交给压缩策略生成摘要，只保留近期原文（初心消息与工具调用—结果原子对不会被拆开）。

```java
ContextCompressionInterceptor compression = new ContextCompressionInterceptor(new HierarchicalCompressionStrategy());
compression.setMaxContextLengthRatio(0.8);   // 触发阈值 = 模型上下文长度 × 比例（默认 0.8）
compression.setTokenTargetRatio(0.3);        // 压缩后总量目标 = 阈值 × 比例（默认 0.3）

ReActAgent agent = ReActAgent.of(chatModel)
    .defaultInterceptorAdd(compression)
    .build();
```

4.3.0 的变化：

* **只按 Token 触发**：不再按消息条数触发。带 `maxMessages` 的构造器、`copyWith(int)`、`setMaxMessages` / `setMessageTriggerFactor` 已弃用（仅为接口兼容保留，不再生效），改用 `new ContextCompressionInterceptor(strategy)` 加 setter；触发比例缺省由 0.75 改为 0.8。
* **压得更狠、压得更少**：非强制压缩的目标按含固定开销的总量算，`tokenTargetRatio` 缺省由 0.7 降为 0.3（约为窗口的 22%），压缩后少留原文、长时间不再压缩，摘要改写少、缓存更稳。服务端报上下文超长时的强制压缩不受影响。
* **单条消息上限**：`perMessageCap` 缺省 `0` 自动推导，封顶 32K Token；最新一组里超大的工具结果只头尾截短、不丢弃。
* **策略接口**：`CompressionStrategy#compress(chatModel, maxRetries, trace, messagesToCompress, context)` 统一多接收一个 `CompressionContext`（系统提示、完整工作记忆、估算 Token、上下文窗口、是否强制压缩；直接调用策略时可为 null），原可选接口 `ContextualCompressionStrategy` 已删除；一次压缩只调用一次策略。
* **层级摘要**：`HierarchicalCompressionStrategy` 默认摘要上限 2500 Token（拦截器的摘要预留下限同为 2500），摘要采用交接式模板；`conversationMode(true)` 可沿用推理请求本身做摘要以提高缓存命中（默认关闭，需先配好 `CacheControl`，否则全额付费且更易被截断）。
* **指标**：`ContextSizeEvent` 新增 `getTrigger()`（`NONE` / `TOKENS` / `FORCE`）、`getCompressionCount()`、`getSummaryTokenCount()`、`isSummaryTruncated()`、`isSummaryIncomplete()`、`getSummaryUsage()`；`ReActTrace#getCompressionCount()` 为本次任务累计压缩次数（新任务清零、续流沿用）。
* **用量入账**：摘要请求也是模型调用（整段对话模式下输入可达整段上下文），实际用量现在计入 `ReActTrace#getMetrics()`；`getSummaryUsage()` 给出本次压缩中摘要请求的用量（独立累加器，不含压缩期间的其它调用）。此前漏记，`maxBudgetUsd` 等基于指标的预算会少算。注意 `Metrics#getCacheRate()` 因此包含摘要请求。

参数、内置策略与设计取舍见 [docs/ContextCompression.md](docs/ContextCompression.md)。

## 九、监控与调试


### 性能监控


```java
// 获取并打印轨迹度量指标
TeamTrace trace = team.getTrace(session);
System.out.println("Total Time: " + trace.getMetrics().getDurationMs() + "ms");
System.out.println("Token Usage: " + trace.getMetrics().getTotalTokens());

// ReAct 智能体：回合与压缩
ReActTrace reActTrace = agent.getTrace(session);
System.out.println("Turns: " + reActTrace.getTurnCount() + ", max turns reached: " + reActTrace.isMaxTurnsReached());
System.out.println("Compressions: " + reActTrace.getCompressionCount());
```

### 拦截器监控

```java
// 自定义监控拦截器
// import org.noear.solon.ai.chat.message.AssistantMessage;
public class MonitoringInterceptor implements ReActInterceptor {
    @Override
    public void onThought(ReActTrace trace, String thoughtContent, AssistantMessage assistantMessage) {
        logger.info("Agent {} 思考: {}", trace.getAgentName(), thoughtContent);
    }
    
    @Override
    public void onAction(ReActTrace trace, String toolName, Map<String, Object> args) {
        logger.info("Agent {} 调用工具: {} 参数: {}", 
            trace.getAgentName(), toolName, args);
    }
    
    @Override
    public void onObservation(ReActTrace trace, String result) {
        logger.info("Agent {} 观察结果: {}", trace.getAgentName(), result);
    }
}
```
