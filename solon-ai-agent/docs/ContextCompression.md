# ContextCompressionInterceptor 使用说明

> **模块**: `solon-ai-agent`
> **包名**: `org.noear.solon.ai.agent.react.intercept`
> **版本**: 3.9.4+ / 4.0.0
> **注解**: `@Preview("3.8.2")`

## 一、概述

`ContextCompressionInterceptor` 是 Solon AI Agent 的**语义保护型上下文压缩拦截器**。它在 Agent 每轮推理开始前（`onReasonStart`）自动检测工作记忆区的大小，当消息数量或 Token 数超过阈值时，对历史消息进行**无损或近无损**的压缩。

### 核心能力

| 能力 | 说明 |
|------|------|
| 初心链保护 | 标记为 `META_FIRST` 的消息（system prompt、用户原始问题）永不压缩 |
| Tool-use 原子对保护 | `Assistant(with tool_calls)` ↔ `ToolMessage` 的调用-结果配对不会被拆散 |
| 多轮追溯保留 | 最后一条是 ToolMessage 时，向前追溯至完整的源头 Assistant(with tool_calls) |
| Token 预算控制 | 精确计算消息 Token 开销，预留摘要空间后按双维度确定保留窗口 |
| MicroCompact 守卫 | 每轮推理前无条件截断超大单条消息，防止单条消息撑爆上下文 |
| 模型感知阈值 | 根据底层模型的 `contextLength` 动态调整压缩触发阈值 |
| PTL 重试机制 | 压缩策略调用 LLM 返回 "prompt too long" 时，自动收窄范围重试 |
| 压缩效果警告 | 压缩后消息数 >= 原始 90% 时输出 warn 日志 |

---

## 二、快速开始

### 2.1 最简用法（零配置，纯裁剪模式）

不调用 LLM，仅执行原子对齐的物理裁剪。适合不需要语义摘要、只需控制上下文大小的场景。

```java
// 创建拦截器，使用默认配置
// 默认: maxContextLengthRatio=0.8, 无压缩策略（只按 Token 触发）
ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor();

// 注册到 ReActAgent
ReActAgent agent = ReActAgent.builder(model)
        .defaultInterceptorAdd(interceptor)
        .build();
```

### 2.2 带 LLM 摘要的标准用法

```java
// 1. 创建压缩策略（LLM 语义摘要），策略直接接收 ChatModel 实例
LLMCompressionStrategy strategy = new LLMCompressionStrategy();

// 2. 创建拦截器（其余参数按需用 setter 调整，见 3.2）
ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(strategy);

// 3. 注册到 Agent
ReActAgent agent = ReActAgent.builder(model)
        .defaultInterceptorAdd(interceptor)
        .build();
```

### 2.3 通过 Harness 引擎使用

Solon AI Harness 已内置默认压缩配置，无需手动创建：

```java
HarnessEngine engine = HarnessEngine.of(workspace, harnessHome)
        .compressionThreshold(0.8)  // 上下文占比（只按 Token 触发）
        .build();
```

Harness 默认只用 `HierarchicalCompressionStrategy`（滚动摘要）。拦截器只按 Token 估算比例触发，不按消息条数。

---

## 三、构造参数详解

### 3.1 构造函数

```java
// 带压缩策略（可为 null，即纯裁剪）
public ContextCompressionInterceptor(CompressionStrategy compressionStrategy)

// 无参：等价于 new ContextCompressionInterceptor(null)
public ContextCompressionInterceptor()
```

带 `maxMessages` 的三个旧构造器与 `copyWith(int)` 已弃用：`maxMessages` 不再生效（只按 Token 触发，见 DR-4），仅为接口兼容保留；上下文比例、重试次数改用 setter。

### 3.2 可调参数（Setter）

| 参数 | Setter | 默认值 | 说明 |
|------|--------|--------|------|
| `maxContextLengthRatio` | `setMaxContextLengthRatio(double)` | 0.8 | 模型上下文窗口使用比例，范围 (0, 1]，用于计算最终 Token 阈值：`contextLength × maxContextLengthRatio`（4.3.0 前为 0.75，见 DR-8） |
| `tokenTargetRatio` | `setTokenTargetRatio(double)` | 0.3 | 压缩后总量的目标 = Token 阈值 × 此比例（约为窗口的 22%），范围 (0, 1]。越小压缩后保留的近期原文越少、下次压缩来得越晚（见 DR-5） |
| `maxMessages` | `setMaxMessages(int)` | / | 已弃用：不再生效（只按 Token 触发），仅为接口兼容保留 |
| `minReservedMessages` | `setMinReservedMessages(int)` | 动态推导（未显式设置时按 Token 预算现算，clamp 到 [3, 20]） | 保留窗口的绝对下限，防止 Token 维度过度截断。显式设置正数即固定为该值（最低 3）；设 ≤0 恢复动态 |
| `maxRetries` | `setMaxRetries(int)` | 3 | LLM 调用网络重试次数 |
| `perMessageCap` | `setPerMessageCap(int)` | 0（自动推导） | 单条消息 Token 硬上限。0 = 按最终 Token 阈值自动推导（不超过半窗口，且封顶 32,000） |
| `defaultContextWindow` | `setDefaultContextWindow(long)` | 128,000 | 模型上下文窗口默认值（当 ChatModel 未提供 contextLength 时回退使用） |

### 3.3 最终 Token 阈值计算

拦截器不使用固定的 `maxTokens` 参数，而是根据模型上下文窗口动态计算：

```
finalTokenThreshold = contextLength × maxContextLengthRatio
```

- 优先使用 `ChatModel.getConfig().getContextLength()`
- 若模型未提供 contextLength，回退到 `defaultContextWindow`（默认 128,000）
- 例如：contextLength=128K, ratio=0.8 → 阈值 102,400 tokens
- **输出预留**：阈值不扣请求的 `max_tokens`（输出上限）。服务端要求「输入 + max_tokens ≤ 窗口」时，比例应满足 `ratio ≤ 1 − max_tokens / contextLength`（如 32K 窗口配 8K 输出，比例不高于 0.75）；否则接近阈值时会先收到超长报错，再经强制压缩重试恢复（多一次失败请求）。常见的 4K ~ 8K 输出在 32K 以上窗口、或不设 `max_tokens` 时不受影响

---

## 四、压缩策略详解

### 4.1 策略接口

```java
@FunctionalInterface
public interface CompressionStrategy {
    ChatMessage compress(ChatModel chatModel, int maxRetries,
                          ReActTrace trace, List<ChatMessage> messagesToCompress);
}
```

传入"过期"消息段，返回一条包含压缩结果的消息（通常为 `UserMessage`）。返回 `null` 表示不生成摘要，拦截器自动回退到原子序列追溯的零成本裁剪路径。

### 4.2 内置策略一览

| 策略 | 类名 | 调用 LLM | 特点 | 适用场景 |
|------|------|----------|------|----------|
| 纯裁剪 | `null` | 否 | 零成本，仅保留最近的原子序列 | 轻量 Agent、对摘要质量无要求 |
| LLM 语义摘要 | `LLMCompressionStrategy` | 是 | 调用 LLM 生成执行进度总结，支持 PTL 重试 | 通用场景 |
| 关键信息提取 | `KeyInfoExtractionStrategy` | 是 | 提取事实/参数/结论，过滤思考过程，支持 PTL 重试 | 需要精确保留关键数据的场景 |
| 层级滚动摘要 | `HierarchicalCompressionStrategy` | 是 | 旧摘要 + 新增量递归合并，记忆链不断裂 | 超长对话、需要无限续航的场景 |
| 向量存储归档 | `VectorStoreCompressionStrategy` | 否 | 消息持久化到向量库，Agent 可通过 `recall_history` 工具回溯 | 需要冷热记忆分离的场景 |
| 组合策略 | `CompositeCompressionStrategy` | 取决于子策略 | 多策略级联，结果按顺序以 Markdown 分割线合并 | 需要多层处理的复杂场景 |

### 4.3 LLMCompressionStrategy

调用 LLM 对过期消息生成简洁的执行进度总结（默认 300 字以内）。

```java
LLMCompressionStrategy strategy = new LLMCompressionStrategy();

// 可选：自定义系统指令
strategy.systemInstruction("请用 200 字总结执行历史，重点保留关键决策和当前状态。");

ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(strategy);
```

**PTL 重试机制**：当待压缩历史本身过大导致 LLM 调用失败（返回 "prompt is too long" 或抛出 context length 异常）时，自动丢弃最旧的一半消息缩小范围后重试，最多重试 3 次。

### 4.4 KeyInfoExtractionStrategy

侧重提取"事实、参数、结论"，过滤掉无用的思考过程。输出格式为 Markdown 列表。支持与 LLMCompressionStrategy 相同的 PTL 重试机制。

```java
KeyInfoExtractionStrategy strategy = new KeyInfoExtractionStrategy();

// 可选：自定义提取指令
strategy.systemInstruction("提取所有用户 ID、订单号和操作结果。");

ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(strategy);
```

### 4.5 HierarchicalCompressionStrategy

将"旧压缩结果"与"新过期的消息"递归合并，确保记忆链条永不断裂。内部通过 `ReActTrace.setExtra()` 维护滚动摘要状态。

```java
HierarchicalCompressionStrategy strategy = new HierarchicalCompressionStrategy();

// 可选：配置摘要最大长度（单位：Token，默认 500）
strategy.maxSummaryLength(500);

// 可选：自定义系统指令
strategy.systemInstruction("合并旧摘要和新历史，保持 500 token 以内。");

ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(strategy);
```

### 4.6 VectorStoreCompressionStrategy

将过期消息持久化到向量库（`RepositoryStorable`），并在上下文中保留一条归档通知。同时注册 `recall_history` 工具，让 Agent 可以主动回溯历史细节。

```java
// 需要一个向量存储实现（如 PgVectorRepository、ChromaRepository 等）
RepositoryStorable repository = new YourRepositoryImpl();

VectorStoreCompressionStrategy strategy = new VectorStoreCompressionStrategy(repository);

// strategy 同时也是 AbsTalent，需注册为 Agent 的 Talent
ReActAgent agent = ReActAgent.builder(model)
        .defaultInterceptorAdd(new ContextCompressionInterceptor(strategy))
        .talent(strategy)  // 注册 recall_history 工具
        .build();
```

Agent 在后续对话中可以通过调用 `recall_history` 工具检索已归档的历史细节：

```
Tool: recall_history(query="用户订单号", limit=3)
```

### 4.7 CompositeCompressionStrategy

按顺序执行所有子策略，将各策略输出以 Markdown 分割线合并为一条摘要消息。
每个子策略独立执行、互不干扰，某个策略异常不会影响其他策略的执行。

> **设计说明**：不需要 FIRST_MATCH 短路模式 —— 如果只需要单个策略，直接将该策略赋值给 `ContextCompressionInterceptor` 即可，无需包一层 Composite。

```java
// 示例：先存档再总结
CompositeCompressionStrategy composite = new CompositeCompressionStrategy()
        .addStrategy(new VectorStoreCompressionStrategy(repository))  // 先存档
        .addStrategy(new KeyInfoExtractionStrategy())                 // 再提取干货
        .addStrategy(new HierarchicalCompressionStrategy());          // 后滚动摘要

ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(composite);
```

### 4.8 自定义策略

实现 `CompressionStrategy` 接口即可：

```java
public class MyStrategy implements CompressionStrategy {
    @Override
    public ChatMessage compress(ChatModel chatModel, int maxRetries,
                                 ReActTrace trace, List<ChatMessage> messagesToCompress) {
        // 1. 过滤初心链消息
        List<ChatMessage> filtered = messagesToCompress.stream()
                .filter(m -> !m.hasMetadata(AgentTrace.META_FIRST))
                .collect(Collectors.toList());
        if (filtered.isEmpty()) return null;

        // 2. 使用 CompressionUtil 统一格式化（推荐）
        String text = CompressionUtil.formatMessages(filtered);

        // 3. 自定义压缩逻辑...

        // 4. 返回带 META_COMPRESSED 标记的消息（推荐使用工具类构建）
        return CompressionUtil.buildCompressedMessage("--- [我的摘要] ---", summaryText);
    }
}
```

---

## 五、压缩执行流程

拦截器在每次 `onReasonStart` 时按以下步骤执行：

```
推理开始 (onReasonStart)
    │
    ├── 0. MicroCompact 守卫 ──────────────────────────────────
    │   对每条消息检查 Token 数，超过 perMessageCap 的做头尾截断。
    │   初心链消息跳过，多模态消息跳过。
    │
    ├── 1. 模型感知阈值判断 ────────────────────────────────────
    │   finalTokenThreshold = contextLength × maxContextLengthRatio
    │   若 Token <= finalTokenThreshold → 不压缩，返回（不按消息条数，见 DR-4）
    │
    ├── 2. 提取初心链 ──────────────────────────────────────────
    │   收集所有 META_FIRST 标记的消息，计算固定 Token 开销
    │
    ├── 3. 计算窗口预算 ────────────────────────────────────────
    │   availableTokens = finalTokenThreshold - fixedTokens
    │   summaryReserve = max(200, availableTokens * 10%)
    │   windowBudget = availableTokens - summaryReserve
    │
    ├── 4. 双维度确定截断点 ────────────────────────────────────
    │   targetByCount  = 按消息数量维度的截断位置
    │   targetByTokens = 按 Token 预算维度的截断位置（从尾向前累加）
    │   minReservedIdx = 保留窗口的绝对下限
    │   targetIdx = max(targetByCount, min(targetByTokens, minReservedIdx))
    │
    ├── 5. 原子对对齐 ──────────────────────────────────────────
    │   若 targetIdx 落在 ToolMessage 上 → 向前回退至配套的 Assistant(with tool_calls)
    │
    ├── 6. 语义连贯补齐 ────────────────────────────────────────
    │   若截断点前一条为空想的 Assistant thought → 一并纳入保留区
    │
    ├── 7. 重构 WorkingMemory ──────────────────────────────────
    │   [初心链] + [过期区压缩结果/零成本裁剪] + [保留窗口]
    │   过期区处理：
    │     - 有压缩策略 → 调用策略.compress()，成功则注入摘要消息
    │     - 无策略或策略返回 null → 原子序列追溯（保留最后一个完整 tool-use 序列）
    │
    ├── 8. 清理孤立消息 + 空壳过滤 ────────────────────────────
    │   removeDanglingToolOutputs: 移除没有配对结果的 Assistant(tool_calls)
    │   和没有配对来源的孤立 ToolMessage
    │   + 过滤空壳 AssistantMessage（既无 content 也无 tool_calls），
    │     避免 DeepSeek/OpenAI API 返回 400 错误
    │
    └── 9. 推送 ContextSizeChunk ───────────────────────────────
        向流式输出推送上下文大小信息（含压缩前后对比数据）
```

---

## 六、保护机制详解

### 6.1 初心链保护（META_FIRST）

被标记为 `AgentTrace.META_FIRST` 的消息**永远不会被压缩或截断**。这通常包括：
- 系统提示词（System Message）
- 用户的原始问题/目标

框架会自动为这些消息注入标记。手动标记方式：

```java
ChatMessage userGoal = ChatMessage.ofUser("请帮我重构这个项目");
userGoal.addMetadata(AgentTrace.META_FIRST, 1);
```

### 6.2 Tool-use 原子对保护

`Assistant(with tool_calls)` 和其对应的 `ToolMessage` 构成一个**原子对**，压缩时不会被拆散：
- 截断点落在 `ToolMessage` 上 → 向前回退至配套的 `Assistant(with tool_calls)`
- 截断点落在 `Assistant(with tool_calls)` 上 → 保留（这是原子对的正确起点）

### 6.3 minReservedMessages 下限保护（动态推导）

防止 Token 维度截断过度压缩保留窗口。**该下限默认按每次压缩的实际 Token 预算动态推导，无需手工调参**：

- **未显式设置时**：从尾部向前累加消息 Token，取能装进 `windowBudget × 0.25` 的最近条数，再 clamp 到 `[3, 20]`。因此保留条数随模型上下文长度自适应，且保护段永远不会显著超出 Token 预算。
- **显式设置时**：`setMinReservedMessages(n)` 传正数即固定为该值（最低 3），优先级高于动态推导；传 ≤0 恢复动态。

```java
// 保持默认 = 动态推导（推荐）
// interceptor.setMinReservedMessages(...) 不调用即可

// 显式锁定：至少保留 5 条非初心消息（覆盖动态推导）
interceptor.setMinReservedMessages(5);
```

> **为什么要动态化**：静态的 `maxMessages/3` 在“单条巨型消息”场景下会撑爆保护段，导致连续压缩抖动，进而连续击穿 Anthropic 前缀缓存（详见 §十四 决策记录 DR-1）。动态推导按 Token 预算收敛保护段，一次压缩即收敛，消除抖动。

### 6.4 MicroCompact 单条消息守卫

在所有裁剪逻辑之前执行，截断超大单条消息：
- 自动推导：`perMessageCap = max(2000, finalTokenThreshold/2)`
- 手动设置：`interceptor.setPerMessageCap(4000)`
- 截断方式：保留首尾各一半 Token，中间插入占位标记
- 跳过初心链消息和多模态消息

### 6.5 模型感知阈值

当 `ChatModel` 配置了 `contextLength` 时，压缩触发阈值自动感知模型上下文窗口：

```
finalTokenThreshold = contextLength × maxContextLengthRatio
触发条件: Token > finalTokenThreshold
```

**注意**：模型感知阈值用于触发判断和压缩目标预算。`maxContextLengthRatio` 默认 0.8，表示使用模型上下文窗口的 80%。

### 6.6 PTL (Prompt-Too-Long) 重试

当压缩策略调用 LLM 失败（返回 "prompt is too long" 或抛出 context length 异常）时：
1. 丢弃最旧的一半消息缩小范围
2. 保留最近的消息（相关性最高）
3. 最多重试 3 次

### 6.7 空壳 AssistantMessage 过滤

当 LLM 返回纯思考响应（如 `` 标签包裹但无实际输出内容、无 tool_calls）时，WorkingMemory 中会产生"空壳" AssistantMessage。这类消息序列化后为 `{"role":"assistant"}`——既缺少 `content` 也缺少 `tool_calls`，会被 DeepSeek / OpenAI 等模型 API 拒绝并返回 400 错误：

```
Error from provider (DeepSeek): Invalid assistant message: content or tool_calls must be set
```

`removeDanglingToolOutputs` 方法在清理孤立工具输出的同时，会过滤掉此类空壳消息。判定条件为 `getResultContent()` 为空 **且** `getToolCalls()` 为空 **且** `getToolCallsRaw()` 为空——三者同时满足才跳过。带实际内容的 AssistantMessage（包括纯思考但 `getResultContent()` 非空的消息）不受影响。

此外，步骤 6 的"语义连贯补齐"也增加了保护：只将带实际内容（`getResultContent()` 非空）的 Assistant thought 纳入保留窗口，避免把空壳消息拉入压缩后的消息列表。

> **与 claude-code-java 的对比**：claude-code-java 的压缩结果仅包含 SystemMessage + UserMessage，不含 AssistantMessage，因此不会触发此问题。但 claude-code-java 也未对上游产生的空 AssistantMessage 做任何拦截，存在潜在风险。本框架通过压缩后过滤机制，在不改变消息序列结构的前提下解决了此问题。

### 6.8 压缩效果警告

压缩后若消息数 >= 原始 90%，输出 warn 日志提示压缩效果不显著，建议调整 `minReservedMessages`。

---

## 七、CompressionUtil 工具类

所有策略实现共享的工具类，位于 `org.noear.solon.ai.agent.react.intercept.compress.CompressionUtil`。

### 常用方法

| 方法 | 说明 |
|------|------|
| `formatMessageForCompression(msg)` | 将单条消息格式化为文本行。AssistantMessage 保留 thought + 工具调用参数（`getArgumentsStr()`），ToolMessage 超过 10000 字符自动截断 |
| `formatMessages(messages)` | 将多条消息拼接为压缩用文本块 |
| `isEmptySummary(summary)` | 检测 LLM 返回是否为"无显著增量"标记 |
| `isPromptTooLong(response)` | 检测 LLM 返回文本是否为 PTL 错误 |
| `isPromptTooLongError(throwable)` | 检测异常链是否包含 PTL 关键词 |
| `buildCompressedMessage(prefix, content)` | 创建带 `META_COMPRESSED` 标记的压缩结果消息 |
| `isObservation(msg)` | 判断消息是否为工具结果或 Observation |
| `isTextObservation(msg)` | 判断 UserMessage 是否为 Observation 文本 |
| `countTokens(text)` | 估算文本 Token 数量（GPT-4o 编码器） |
| `getEncoding()` | 获取共享的 Encoding 实例，供拦截器复用，避免重复加载编码注册表 |

### 自定义策略推荐用法

```java
public class MyStrategy implements CompressionStrategy {
    @Override
    public ChatMessage compress(ChatModel chatModel, int maxRetries,
                                 ReActTrace trace, List<ChatMessage> messagesToCompress) {
        // 1. 过滤初心链
        List<ChatMessage> filtered = messagesToCompress.stream()
                .filter(m -> !m.hasMetadata(AgentTrace.META_FIRST))
                .collect(Collectors.toList());
        if (filtered.isEmpty()) return null;

        // 2. 统一格式化（推荐）
        String text = CompressionUtil.formatMessages(filtered);
        if (CompressionUtil.isEmptySummary(text)) return null;

        // 3. 压缩逻辑...

        // 4. 构建结果消息（推荐）
        return CompressionUtil.buildCompressedMessage("--- [我的摘要] ---", result);
    }
}
```

---

## 八、ContextSizeChunk 事件

压缩时通过流式输出推送 `ContextSizeEvent`，让用户侧感知上下文状态。

### 字段说明

| 字段 | 类型 | 说明 |
|------|------|------|
| `messageCount` | int | 当前上下文总消息数 |
| `tokenCount` | int | 当前上下文总 Token 数（估算） |
| `compressed` | boolean | 本次是否触发了压缩 |
| `beforeMessageCount` | int | 压缩前消息数（未压缩时为 0） |
| `afterMessageCount` | int | 压缩后消息数（未压缩时为 0） |
| `beforeTokenCount` | int | 压缩前 Token 数（未压缩时为 0） |
| `afterTokenCount` | int | 压缩后 Token 数（未压缩时为 0） |

### 消费示例

```java
// 在流式输出中消费 ContextSizeChunk
agent.prompt("帮我分析这段代码")
        .stream(chunk -> {
            if (chunk instanceof ContextSizeChunk) {
                ContextSizeChunk csc = (ContextSizeChunk) chunk;
                if (csc.isCompressed()) {
                    System.out.printf("上下文压缩: %d→%d 消息, %d→%d tokens%n",
                            csc.getBeforeMessageCount(), csc.getAfterMessageCount(),
                            csc.getBeforeTokenCount(), csc.getAfterTokenCount());
                }
            }
        })
        .call();
```

---

## 九、Token 估算机制

拦截器使用 `jtokkit` 库（GPT-4o 编码器）进行 Token 估算。Encoding 实例由 `CompressionUtil` 统一管理，拦截器通过 `CompressionUtil.getEncoding()` 复用，避免重复加载编码注册表。

### 估算范围

| 维度 | 包含内容 |
|------|----------|
| 消息内容 | `ChatMessage.getContent()` |
| 工具调用 | `AssistantMessage` 的 `toolCalls`（name + arguments + 结构开销） |
| 系统提示词 | `systemPrompt` 文本 |
| 工具定义 | `FunctionTool` 的 name + description + inputSchema（仅 NATIVE_TOOL 模式） |
| 结构开销 | 每条消息 +4 tokens，总体 +3 tokens |

### 缓存优化

Token 计算结果缓存在消息元数据 `META_TOKEN_SIZE` 中，避免每轮重复编码。当消息内容被截断后，缓存自动清除以触发重算。

---

## 十、最佳实践

### 10.1 参数调优建议

| 场景 | maxContextLengthRatio | 推荐策略 |
|------|----------------------|----------|
| 轻量 Agent（快速问答） | 0.75 | `null`（纯裁剪） |
| 通用 Agent（工具调用） | 0.8 | `LLMCompressionStrategy` |
| 代码 Agent（长文件操作） | 0.8 | `HierarchicalCompressionStrategy` |
| 超长对话（客服/陪聊） | 0.8 | `HierarchicalCompressionStrategy` |
| 冷热记忆分离 | 0.8 | `VectorStoreCompressionStrategy` |

> 上表为推荐值，缺省是 0.8；轻量问答场景可再压低一点（少调模型、阈值触得早）。

### 10.2 perMessageCap 调优

| 场景 | 建议 | 原因 |
|------|------|------|
| 默认 | 0（自动推导） | 自动适配 finalTokenThreshold |
| 代码 Agent（读大文件） | 3000-5000 | 工具输出可能超大，需要控制单条上限 |
| 精确问答 | 0 | 工具输出通常不大，无需额外限制 |

### 10.3 策略组合建议

```java
// 推荐组合：先存档再总结（Harness 默认方案）
CompositeCompressionStrategy strategy = new CompositeCompressionStrategy()
        .addStrategy(new KeyInfoExtractionStrategy())       // 提取关键信息
        .addStrategy(new HierarchicalCompressionStrategy()); // 滚动更新摘要

// 高级组合：向量归档 + LLM 摘要
CompositeCompressionStrategy strategy = new CompositeCompressionStrategy()
        .addStrategy(new VectorStoreCompressionStrategy(repo))  // 冷记忆归档
        .addStrategy(new LLMCompressionStrategy());              // 热记忆摘要
```

### 10.4 自定义压缩 Prompt

每个 LLM 策略都支持自定义 `systemInstruction`：

```java
LLMCompressionStrategy strategy = new LLMCompressionStrategy()
        .systemInstruction(
            "## 角色\n你是代码审查助手，请总结代码变更历史。\n" +
            "## 要点\n1. 修改了哪些文件\n2. 解决了什么问题\n3. 当前状态\n" +
            "## 约束\n不超过 200 字，不要包含废话。"
        );
```

---

## 十一、元数据标记

| 标记 | 值 | 说明 |
|------|----|------|
| `META_FIRST` | `AgentTrace.META_FIRST` | 初心链标记，标记的消息永不压缩 |
| `META_COMPRESSED` | `ContextCompressionInterceptor.META_COMPRESSED` (`"_compressed"`) | 压缩结果标记，标识该消息是压缩产生的摘要 |
| `META_TOKEN_SIZE` | `"token_size"`（内部） | Token 数缓存，避免重复编码 |

---

## 十二、注意事项

1. **压缩策略为 null 时**：拦截器不调用 LLM，仅执行物理裁剪。即使配置了压缩策略，当拦截器内部的 `compressionStrategy` 为 null 时也不会触发 LLM 调用。
2. **压缩策略返回 null 时**：自动回退到原子序列追溯的零成本裁剪路径，不会丢失最近一轮的完整 tool-use 序列。
3. **多模态消息**：`MicroCompact` 守卫跳过多模态消息（含图片块等），不做内容截断。
4. **含 toolCalls 的 AssistantMessage**：不做 content 截断，避免损坏推理链/原子对。
5. **模型感知阈值**：需要 `ChatModel.getConfig().getContextLength()` 返回大于 0 的值才生效，否则回退到 `defaultContextWindow`（默认 128,000）。
6. **`copyWith` 方法**：用于创建带有新参数的拦截器副本，共享相同的 `compressionStrategy`。
7. **Harness 默认配置**：如果未通过 Builder 显式设置 `compressionInterceptor`，Harness 会自动创建 `CompositeCompressionStrategy(KeyInfo + Hierarchical)` 的默认配置。

---

## 十三、类关系图

```
ContextCompressionInterceptor (implements ReActInterceptor)
    │
    ├── 压缩策略接口
    │   └── CompressionStrategy (@FunctionalInterface)
    │       ├── LLMCompressionStrategy         ── LLM 语义摘要 + PTL 重试
    │       ├── KeyInfoExtractionStrategy      ── 关键信息提取 + PTL 重试
    │       ├── HierarchicalCompressionStrategy ── 层级滚动摘要
    │       ├── VectorStoreCompressionStrategy ── 向量存储归档 + recall_history 工具
    │       └── CompositeCompressionStrategy   ── 组合策略 (级联合并)
    │
    ├── 工具类
    │   └── CompressionUtil                    ── 消息格式化、截断、PTL 检测、Token 估算、结果构建
    │
    ├── 事件输出
    │   └── ContextSizeChunk                   ── 上下文大小状态块
    │
    └── Harness 集成
        ├── HarnessOptions                     ── 配置持有
        └── HarnessEngine                      ── 默认配置创建 + Builder 模式接入
```

---

## 十四、设计决策记录 (ADR)

本章记录若干关键设计决策及其论证过程，避免同类问题被反复提出与重新论证。

### DR-1：minReservedMessages 采用 Token 预算动态推导（已落地）

**决策**：`minReservedMessages` 默认不再取静态 `max(3, maxMessages/3)`，改为每次压缩时按当次 Token 预算现算——从尾部向前累加消息 Token，取能装进 `windowBudget × 0.25` 的最近条数，clamp 到 `[3, 20]`；`setMinReservedMessages(正数)` 仍可显式覆盖。

**动机（故障模式）**：静态值在“单条巨型消息（如大文件工具输出）”场景下会撑爆保护段——保护段按条数固定，但一条消息就可能超出整个窗口预算，导致压缩后仍超阈值 → 下一轮立即再次压缩 → **连续压缩抖动**。而每次压缩都会在 Anthropic 前缀缓存中段插入摘要形成变化点，**连续抖动 = 连续击穿前缀缓存**，全价重算。

**收益（三重）**：
1. 省去抖动带来的重复摘要 LLM 调用；
2. 保护段随模型上下文长度自适应（大窗口模型不再被 `maxMessages/3` 卡死）；
3. 消除连续压缩，避免连续击穿前缀缓存。

**边界**：仅改这一项。`maxMessages` 未动、未加禁用开关、未在拦截器补缓存标记、未改摘要插入位置（理由见 DR-2 / DR-3）。

### DR-2：不允许 maxMessages 为 0（不提供“禁用条数限制”）——已被 DR-4 取代

**决策**：`maxMessages` 维持最低强制为 10，**不允许设 0 以禁用条数维度限制**。

**论证**：

1. **“固定值不适配不同模型”是伪需求**——token 维度早已由 `contextLength × maxContextLengthRatio → windowBudget` 随模型自动伸缩。`maxMessages` 剩下的唯一职责是“token 远未触顶时主动限制携带条数”，用于成本 / 延迟 / 注意力控制。禁用它不是“更适配”，而是关掉一个正在干活的保护。

2. **与现有 caching 架构冲突**——Anthropic 方言采用“静态前缀 + 历史滚动断点”的**前缀严格匹配**缓存，命中依赖前缀逐字节稳定。禁用 `maxMessages` 会让历史一路涨到 `windowBudget`（75%）才压缩：历史 token 每轮全价重发，且压缩来得更晚更剧烈、一次击穿的前缀更长。**维持历史窗口稳定（即保留 maxMessages）恰恰是让 caching 持续命中的必要条件。**

3. **工程成本不划算**——允许 0 要在触发判断、`targetByCount`、`messageBudget`、`convergeToBudget` 等多处铺 ≤0 特判；而真正会设 0 的仅极少数深度用户，零配置用户默认 15、无感知。收益覆盖面小、维护面散、还可能损缓存，性价比为负。

**结论**：`maxMessages` 的固定值不是缺陷，而是当前 caching 架构下维持前缀稳定的**特性**。

### DR-3：缓存标记归 Dialect 层，不在压缩拦截器内实现（不做）

**决策**：不在 `ContextCompressionInterceptor` 内为消息补打缓存标记。`markStaticContextBoundary` 只打 debug 日志、不做标记，是**正确的分层**而非缺陷。

**论证**：`cache_control` 是协议细节，只有 Dialect 层知道各家差异——Anthropic 用 `cache_control` block、DeepSeek 用 `prompt_cache_key`、OpenAI Responses 用 `previous_response_id`。拦截器操作的是 `ChatMessage` 抽象、拿不到也不该拿 HTTP JSON 节点。让拦截器打缓存标记会把协议知识泄露到通用层，且对非 Anthropic 方言毫无意义。此外，Anthropic 方言的“静态前缀 + 历史滚动断点（`applyMessageCacheBreakpoints`）”已实现完整增量缓存，历史消息缓存**已是既成事实，无需在拦截器补做**。

**若未来确需“用满上下文”**：正确的前置改造不是放开 `maxMessages`，而是在压缩策略侧把“摘要替换中段”改为“摘要追加尾部”，将前缀变化点后移以减少缓存失效范围——这是另一个量级的工程，且只对前缀严格匹配类缓存有收益，应先用真实的缓存命中率指标证明现状不足再动手。

### DR-4：只按 Token 触发，去掉消息条数维度（取代 DR-2，4.3.0，gitee IL057J）

**决策**：拦截器只按 Token 估算比例触发压缩，内部不再有 `maxMessages` / `messageTriggerFactor`。构造器里的 `maxMessages` 参数、`setMaxMessages`、`setMessageTriggerFactor`、`copyWith(int)` 的参数只为接口兼容保留，不再生效。强制压缩（服务端报超长）仍按失败次数逐级收紧条数。

**论证**：

1. **实测与 DR-2 的推断相反**——IL057J 在 1M 窗口模型上对照：未越过 100 条线的代理缓存命中 95%，越线的只有 72%～73%；放宽条数后回到 97%。历史只追加不改写时前缀缓存本来就命中，并非“每轮全价重发”；每次压缩改写摘要才是击穿缓存的主因，按条数触发只会让它来得更频繁。
2. **条数与花费、窗口压力都不对应**——100 条短消息可能只有几千 Token。opencode 与 Claude Code 都只按 Token 判断。
3. **单条巨型输出另有处理**——自动单条上限封顶 32,000 Token，终端的 read / grep 单次返回 50KB。

### DR-5：压缩后只留近期一小部分原文（tokenTargetRatio 0.7 → 0.3，4.3.0，gitee IL057J）

**决策**：`tokenTargetRatio` 默认由 0.7 改为 0.3，压缩后总量降到 Token 阈值的 30%（约为窗口的 22%，含固定开销与摘要），参照 deepseek-harness（默认触发 80%、保留约 16% 窗口的近期原文 + 摘要）。

**论证**：

1. **压缩次数主要取决于压完后留了多少**——0.7 时 1M 窗口压完只能再长约 22.5 万 Token 就再次触发，0.3 时约 52.5 万，压缩次数约为原来的 2/5。每次压缩都会改写摘要、使之后的缓存失效，并多一次摘要调用。
2. **按比例而不按固定值**——opencode 固定保留约 15k Token，在 32k 与 1M 窗口上一个太多一个太少；按比例大小窗口都适用，且沿用已有的 `tokenTargetRatio`，不加新机制。
3. **不牺牲已有的保真规则**——最新一轮只截短不删除、最少保留条数、工具调用与结果不拆开都照旧；固定开销大的小窗口仍有「可变部分至少留可用预算一半」的下限。
4. **触发比例不跟着提高**——Token 是本地估算，需要余量；本条只动“压完留多少”，触发比例当时没动（0.75 → 0.8 是同批另做的调整，见 DR-8）。

**代价与待验证**：原样保留的对话变少，更依赖摘要质量。需要在真实长任务上对比缓存命中率与总 Token。

### DR-6：整段对话模式保持缺省关闭，harness 另配开关（4.3.0）

**决策**：`HierarchicalCompressionStrategy.conversationMode` 缺省仍为 false；摘要上限不变（缺省 2500，受拦截器预算约束）。harness 新增 `Builder.compressionConversationMode(Boolean)`，只下发到引擎自建的策略。

**论证**：

1. **缓存收益是实测的**——摘要请求与推理请求同前缀，命中约 0% → 66%~68%（deepseek-harness 的默认做法同此）。
2. **不改缺省值**——代价同样是实测的：模型看得到未裁剪的工具输出，摘要超长比例按 2000 计约 6% → 40%；不上报或不折价缓存的服务没有收益。超长比例靠 `ContextSizeEvent.isSummaryTruncated()` 在真实会话上观察，确认真的不够用再加专门的摘要上限（暂不引入“显式/隐式两态”的缺省放宽）。
3. **原来只能整体自行装配**——经 `compressionInterceptor(...)` 自装后，构建期的阈值 / 上下文长度下发与运行期 `setModelRetries` 的同步都不再生效（只有引擎自建的那个会被更新）；开关让它仍是引擎自建的。

### DR-7：阈值不扣输出预留（不做，4.3.0）

**决策**：不读取请求的 `max_tokens` 从窗口中扣除，只在 3.3 节说明比例的取值约束。

**论证**：只有 `max_tokens` 超过窗口约 20% 时才会撞上（小窗口配大输出，如思考型模型）；harness 与 soloncode 缺省不设输出上限；撞上时超长重试会自动恢复。它与已删除的拦截器 `maxTokens`（输入预算，已由比例取代）不是同一个东西。若有用户反馈超长重试频繁，再按 `min(W × ratio, W − max_tokens − 余量)` 读取已有选项实现，不加配置项。

### DR-8：触发比例缺省 0.75 → 0.8（4.3.0，gitee IL057J）

**决策**：`maxContextLengthRatio` / harness `compressionThreshold` 缺省由 0.75 改为 0.8（常量 `MAX_CONTEXT_LENGTH_RATIO_DEFAULT`、`HarnessOptions.compressionMaxContextRatio`）。

**论证**：

1. **和删掉条数维度是一件事**——条数不再提前触发后，唯一的安全阀就是这个比例；0.8 与 deepseek-harness 的缺省口径（80%）一致，比 0.75 少一次无谓压缩；比 opencode 的「窗口 − max(15%, 16k)」（大窗口下约 0.85）更保守。
2. **余量仍够**——比例决定的是本地 Token 估算的触发线，0.8 之后到窗口边界还有 20%，够吸收估算误差与单轮增长；真撞上服务端超长还有强制压缩兜底（DR-4 的收敛链不变）。
3. **是“缺省值”不是“固定值”**——阈值本来就按模型上下文现算，宿主仍可用 `compressionThreshold(...)` 按窗口大小调；小窗口配大 `max_tokens` 的模型应压回 0.75 或更低（见 3.3 节的取值约束）。

**代价**：上下文更满才发现超限，逼近窗口时更容易先吃到一次服务端超长报错、再经强制压缩重试恢复（多一次失败请求）。这条记录原本漏了（代码与 DR-5 同批改，文档没跟上），由 DR-5 的第 4 条指到这里。

### DR-9：摘要请求的用量计入主指标，并用独立累加器透明化（4.3.0）

**决策**：压缩过程中每次拿到响应的摘要调用，其 `AiUsage` 经 `CompressionUtil.addCompressionUsage(..)` 记两处——轨迹主指标 `ReActTrace#getMetrics()`（计费口径），以及本次压缩专设的累加器 `CompressionUtil.SUMMARY_USAGE_KEY`（事件口径）；`ContextSizeEvent#getSummaryUsage()` 返回后者。不单开「压缩指标桶」。

**论证**：

1. **漏账是实质缺陷**——全仓 `addUsage` 原只有主推理、`SimpleAgent`、`SupervisorTask` 三处。层级摘要（`callConversation` / `mergeOnce`）与 `CompressionUtil.compressWithPTLRetry`（`LLM` / `KeyInfoExtraction` 走它）都没记。一次压缩最多 3 次模型调用，整段对话模式下摘要请求的输入是整段上下文 + 工具定义，成本可以超过好几个普通回合。`HarnessHost` 的 `RunUsage`、CLI 的 `maxBudgetUsd`、宿主看板与缓存命中率全部因此偏低——**预算会被静默超出**。
2. **事件不能用「指标前后差值」反推**——起初的写法是在压缩入口取 `metrics.snapshot()`，出口算 `deltaSince`。这只能得到「本次压缩期间主指标的增量」，不等于「摘要请求的用量」：压缩期间任何其它 `addUsage`（例如 `VectorStoreCompressionStrategy` 归档到向量库时触发的 embedding 调用，一旦有人给它补上入账）都会静默混进来。改成显式累加器后，只有 `addCompressionUsage(..)` 这一条路径写它，语义封闭。
3. **累加器的传递方式**——压缩入口 `new Metrics()` 写入 `trace.extras`，`finally` 里移除，机制与已有的 `SUMMARY_BUDGET_KEY` 一致：不改 `CompressionStrategy` 接口，策略侧无感知。
4. **不新开指标桶**——`getCacheRate()` 会把文本稿摘要（命中率≈0）算进去，把「主循环缓存命中率」拉低。但这属于语义说明的事：计费真实优先。等真有人需要区分再加第二个桶，不为尚未提出的需求付出 API 代价。
5. **有响应就记**——`RetryTask` 内抛异常的尝试没有响应、拿不到 usage，不记；服务端以内容文本形式返回超长提示（PTL）的那次是真实调用，照记（会有 PTL 文本响应 + 截短重试两次）。
6. **与父级聚合不冲突**——子 trace 用 `deltaSince(baseline)` 汇总，压缩发生在同一 trace 内、算在增量里，不会重复计入。`VectorStoreCompressionStrategy` 自身不调模型；但它的向量库归档会间接触发 embedding 调用，**该部分仍未入账**（见遗留）。

**已知语义变化**：`Metrics#getCacheRate()` 现在包含摘要请求（整段对话模式命中 66%~68% 接近中性，文本稿模式会拉低）。

**遗留**：

- 向量归档的 embedding 用量仍未入账（与本次改动无关，属另一条路）。累加器的隔离设计已保证：将来补上时不会污染 `getSummaryUsage()`。
- `ContextSizeEvent` 仍只在有流式 sink 时推送（非流式调用看不到压缩发生过，但压缩次数与摘要用量照常计入主指标）。这是既有不一致，不在本次改动范围。
