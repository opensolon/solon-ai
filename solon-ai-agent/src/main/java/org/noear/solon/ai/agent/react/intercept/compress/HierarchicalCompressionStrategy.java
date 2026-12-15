/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.agent.react.intercept.compress;

import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.i18n.AgentI18n;
import org.noear.solon.ai.agent.i18n.AgentI18nKeys;
import org.noear.solon.ai.AiUsage;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.intercept.CompressionContext;
import org.noear.solon.ai.agent.react.intercept.CompressionStrategy;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.react.intercept.ContextSizeEvent;
import org.noear.solon.ai.agent.react.task.ReasonTask;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.ChatRequestDesc;
import org.noear.solon.ai.chat.ChatResponse;
import org.noear.solon.ai.chat.content.ContentBlock;
import org.noear.solon.ai.chat.content.TextBlock;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.ToolMessage;
import org.noear.solon.ai.chat.message.UserMessage;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.core.util.Assert;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Objects;

/**
 * 层级滚动压缩策略
 * 核心逻辑：将“旧压缩结果”与“新过期消息”合并；整体请求 PTL 时仅执行一次两段式降级，
 * 单次压缩最多触发 3 次模型调用。
 *
 * <p>开启 {@link #conversationMode(boolean)} 时（需拦截器提供请求上下文），沿用推理请求本身
 * （系统提示、工具定义、原始消息）并在末尾追加摘要指令，可复用提示词缓存；放不下时先截短较早的
 * 工具输出（最新一组不动）再试，仍不行或模型不按要求作答时回退到上述文本稿方式。</p>
 *
 * @author noear
 * @since 3.9.4
 */
public class HierarchicalCompressionStrategy implements CompressionStrategy {
    private static final Logger log = LoggerFactory.getLogger(HierarchicalCompressionStrategy.class);

    // 1. 定义系统指令（静态部分；为 null 时按语言使用内置文案）
    private String systemInstruction;

    /**
     * 压缩结果 Token 长度硬性保护的默认值（按 Token 计量，与拦截器一致）。
     * <p>拦截器另按模型上下文分配摘要预算并做最终把关，小上下文模型会自动收紧。
     * 实测内置模板写出的交接记录中位约 1800、p90 约 2300 Token，取 2500 让绝大多数不被截断。</p>
     *
     * @since 4.3.0
     */
    public static final int DEFAULT_MAX_SUMMARY_LENGTH = 2500;

    private int maxSummaryLength = DEFAULT_MAX_SUMMARY_LENGTH;

    private static final String STRATEGY_LASTSUMMARY_KEY = "agent:summary:hierarchical";
    private static final int MAX_MODEL_CALLS = 3;

    // 是否把本轮任务作为只读锚点交给摘要模型（gitee IKZUUD）
    private boolean taskAnchor = true;

    // 整段对话模式（沿用推理请求前缀，复用提示词缓存）
    private boolean conversationMode = false;

    // 整段对话模式：截短较早工具输出时每条保留的 Token 数（头尾各半）
    private static final int CONVERSATION_CLIP_TOKENS = 500;
    // 整段对话模式：为摘要输出之外的余量（思考、标记、估算误差）
    private static final int CONVERSATION_OUTPUT_SLACK = 1024;

    /**
     * 是否启用整段对话模式（默认 false）。
     *
     * <p><b>不开启（默认）</b>：把过期历史格式化成纯文本（每条工具结果最多
     * {@link CompressionUtil#DEFAULT_MAX_TOOL_RESULT_LENGTH} 字符），连同旧摘要、任务锚点组成一条用户消息，
     * 请模型按系统指令合并出新的交接记录。请求只含压缩后的文本与摘要指令，与推理请求无关。</p>
     *
     * <p><b>开启</b>：把本轮推理请求原样（系统提示、工具定义、完整消息，含仍会保留的近期消息）发出去，
     * 末尾追加一条摘要指令；模型看到的是原始内容而不是裁剪过的文本稿。因此：
     * <ul>
     *   <li>可以复用推理请求的提示词缓存（工具定义与顺序一致，前缀不变）；文本稿方式每次都是全新前缀，
     *       基本不命中缓存。实测（Opus-5-5，32k 窗口）摘要请求缓存命中约 0% → 66%~68%，
     *       每次摘要未命中缓存的输入持平或下降约 1/4。</li>
     *   <li>摘要能看到未裁剪的工具输出与仍保留的近期消息，往往写得更长、更容易被限长截断
     *       （同一模型按 2000 Token 计，超长比例实测约 6% → 40%；另一模型 48% → 59%）。</li>
     *   <li>每次摘要请求都携带整段对话，节省多少取决于缓存命中率与缓存计费折扣；
     *       不上报或不折价缓存的服务上没有收益，因此不作为默认。</li>
     *   <li><b>需配合 {@code CacheControl}</b>：收益全在“缓存折价”上。没配缓存（模型级或代理级）时
     *       请求从一段文本变成整段对话加工具定义，全额付费且更容易被截断，开了反而亏。</li>
     *   <li>不需要任务锚点（任务原文就在对话里），本模式不附加锚点。</li>
     * </ul>
     * 降级链：放不下或服务端报超长时，先把较早的工具输出截成头尾各半再试（最新一组不动）；
     * 模型没写出文本或缺「当前断点/下一步」时提醒一次；仍不行则回退文本稿方式，最坏与不开启时相同。
     * 需要拦截器传入 {@link org.noear.solon.ai.agent.react.intercept.CompressionContext}；
     * 上下文为 null（直接调用策略）时一律走文本稿方式。
     * 摘要请求的实际用量（含缓存读写）计入 {@link ReActTrace#getMetrics()}，并经
     * {@link ContextSizeEvent#getSummaryUsage()} 给出本次压缩的增量。</p>
     *
     * @since 4.3.0
     */
    public HierarchicalCompressionStrategy conversationMode(boolean conversationMode) {
        this.conversationMode = conversationMode;
        return this;
    }

    /**
     * 是否把本轮任务作为只读锚点交给摘要模型（默认 true）
     *
     * @since 4.3.0
     */
    public HierarchicalCompressionStrategy taskAnchor(boolean taskAnchor) {
        this.taskAnchor = taskAnchor;
        return this;
    }

    private String taskAnchorOf(ReActTrace trace) {
        return taskAnchor ? CompressionUtil.taskAnchor(trace, CompressionUtil.DEFAULT_TASK_ANCHOR_MAX_TOKENS) : "";
    }

    public HierarchicalCompressionStrategy systemInstruction(String systemInstruction) {
        this.systemInstruction = systemInstruction;
        return this;
    }

    /**
     * 获取系统指令（显式设置优先，否则按语言使用内置文案）
     *
     * @param locale 语言（null 时使用默认语言）
     * @since 4.2
     */
    public String getSystemInstruction(Locale locale) {
        return instructionOf(locale, false);
    }

    /**
     * @param conversation 是否为整段对话模式（处理逻辑不同）
     */
    private String instructionOf(Locale locale, boolean conversation) {
        if (systemInstruction != null) {
            return systemInstruction;
        }
        String logic = conversation
                ? AgentI18n.fmt(locale, AgentI18nKeys.COMPRESS_HIERARCHICAL_LOGIC_CONVERSATION,
                "prefix", getSummaryPrefix(locale))
                : AgentI18n.get(locale, AgentI18nKeys.COMPRESS_HIERARCHICAL_LOGIC_MERGE);
        return AgentI18n.fmt(locale, AgentI18nKeys.COMPRESS_HIERARCHICAL_SYSTEM,
                "position", AgentI18n.get(locale, AgentI18nKeys.COMPRESS_HIERARCHICAL_HEADING_POSITION),
                "next", AgentI18n.get(locale, AgentI18nKeys.COMPRESS_HIERARCHICAL_HEADING_NEXT),
                "logic", logic);
    }

    /**
     * 摘要是否写了内置模板的两个必写节（当前断点、下一步）。
     * <p>识别所有内置语言的标题（模型可能按历史内容的语言作答），英文忽略大小写。</p>
     *
     * @param summary 摘要正文
     * @since 4.3.0
     */
    public static boolean hasRequiredSections(String summary) {
        if (Assert.isEmpty(summary)) {
            return false;
        }
        String text = summary.toLowerCase(Locale.ROOT);
        return containsAny(text, AgentI18nKeys.COMPRESS_HIERARCHICAL_HEADING_POSITION)
                && containsAny(text, AgentI18nKeys.COMPRESS_HIERARCHICAL_HEADING_NEXT);
    }

    private static boolean containsAny(String lowerText, String key) {
        for (String heading : CompressionUtil.textsOfAllLocales(null, key)) {
            if (Assert.isNotEmpty(heading) && lowerText.contains(heading.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 获取摘要前缀
     *
     * @param locale 语言（null 时使用默认语言）
     * @since 4.2
     */
    public static String getSummaryPrefix(Locale locale) {
        return AgentI18n.get(locale, AgentI18nKeys.COMPRESS_HIERARCHICAL_SUMMARY_PREFIX);
    }

    /**
     * 是否为本策略生成的摘要文本（识别所有内置语言的前缀，兼容会话中切换语言）
     *
     * @param content 消息文本
     * @since 4.2
     */
    public static boolean isSummaryContent(String content) {
        if (content == null) {
            return false;
        }
        for (String prefix : CompressionUtil.textsOfAllLocales(null, AgentI18nKeys.COMPRESS_HIERARCHICAL_SUMMARY_PREFIX)) {
            if (content.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    public HierarchicalCompressionStrategy maxSummaryLength(int maxSummaryLength) {
        if (maxSummaryLength <= 0) {
            throw new IllegalArgumentException("maxSummaryLength must be greater than 0");
        }
        this.maxSummaryLength = maxSummaryLength;
        return this;
    }

    /**
     * 压缩过期历史，将旧摘要与新增历史合并。
     * <p>
     * 注意：{@code maxRetries} 在本策略中不生效。单次压缩最多调用模型 {@value MAX_MODEL_CALLS} 次
     * （1 次整体尝试 + PTL 后 2 次分块降级），普通异常不重试。
     *
     * @param chatModel      聊天模型
     * @param maxRetries     未使用，保留以匹配接口签名
     * @param trace          执行轨迹
     * @param messagesToCompress 待压缩消息
     * @param context            本次压缩的请求上下文；为 null 时只用文本稿方式
     * @return 压缩消息；失败时返回 null，由编排器执行 fallback
     */
    @Override
    public ChatMessage compress(ChatModel chatModel, int maxRetries, ReActTrace trace,
                                List<ChatMessage> messagesToCompress, CompressionContext context) {
        if (conversationMode && context != null && !context.getMessages().isEmpty()) {
            final String lastSummary = storedSummaryOf(trace);
            Locale locale = CompressionUtil.localeOf(trace);
            if (pureExpiredOf(messagesToCompress, !lastSummary.isEmpty()).isEmpty()) {
                return buildMessage(locale, lastSummary);
            }

            String candidate = null;
            int limit = effectiveSummaryLimit(trace, locale);
            try {
                candidate = summarizeConversation(chatModel, trace, context, limit, locale);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("Hierarchical compression interrupted");
                return null;
            } catch (Error e) {
                throw e;
            } catch (Throwable e) {
                log.warn("Hierarchical conversation-mode summary failed, fallback to transcript: {}", e.toString());
            }

            if (candidate != null) {
                return finish(trace, locale, candidate, limit);
            }
            // 放不下、被拒或模型未按要求作答：回退文本稿方式（独立调用预算）
        }

        return compressByTranscript(chatModel, trace, messagesToCompress);
    }

    /**
     * 文本稿方式：把过期历史格式化为文本交给模型合并（{@link #conversationMode(boolean)} 未开启或整段对话方式失败时使用）
     */
    private ChatMessage compressByTranscript(ChatModel chatModel, ReActTrace trace,
                                             List<ChatMessage> messagesToCompress) {
        final String lastSummary = storedSummaryOf(trace);
        List<ChatMessage> pureExpired = pureExpiredOf(messagesToCompress, !lastSummary.isEmpty());

        Locale locale = CompressionUtil.localeOf(trace);

        if (pureExpired.isEmpty()) {
            return buildMessage(locale, lastSummary);
        }

        try {
            // 正常路径仅调用一次；确认 PTL 后只执行一次两段式降级。
            CallBudget callBudget = new CallBudget(MAX_MODEL_CALLS);
            int limit = effectiveSummaryLimit(trace, locale);
            String candidate = mergeWithSingleSplit(chatModel, trace,
                    lastSummary, pureExpired, callBudget, limit);
            // 文本稿方式：模板完整性只记为指标（不重试）；自定义指令不检查
            return finish(trace, locale, candidate, limit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Hierarchical compression interrupted");
            return null;
        } catch (Error e) {
            throw e;
        } catch (Throwable e) {
            log.error("Hierarchical compression failed", e);
            // null 明确表示本轮压缩失败，由编排器保留旧摘要并执行安全裁剪。
            return null;
        }
    }

    private static String storedSummaryOf(ReActTrace trace) {
        String storedSummary = trace.getExtraAs(STRATEGY_LASTSUMMARY_KEY);
        return storedSummary == null ? "" : storedSummary;
    }

    /**
     * 过滤初心，只总结“中间增量”。
     * 已有自身滚动摘要时，跳过旧压缩消息：它们承载的信息已在 lastSummary 里（生成 lastSummary 的那次调用
     * 看到的是同一批历史），再放进“新增历史”就会重复注入（gitee IKZUUD）。
     * 没有自身摘要时（首次压缩、中途换策略、从快照恢复后丢了状态），仍以旧压缩消息为起点延续摘要链。
     */
    private static List<ChatMessage> pureExpiredOf(List<ChatMessage> messagesToCompress, boolean hasStoredSummary) {
        List<ChatMessage> pureExpired = new ArrayList<>();
        if (messagesToCompress != null) {
            for (ChatMessage message : messagesToCompress) {
                if (message.hasMetadata(AgentTrace.META_FIRST)) {
                    continue;
                }
                if (hasStoredSummary && message.hasMetadata(ContextCompressionInterceptor.META_COMPRESSED)) {
                    continue;
                }
                pureExpired.add(message);
            }
        }
        return pureExpired;
    }

    /**
     * 限长、记录质量指标、提交滚动摘要并构建结果消息（两种方式共用）
     */
    private ChatMessage finish(ReActTrace trace, Locale locale, String candidate, int limit) {
        boolean incomplete = systemInstruction == null && !hasRequiredSections(candidate);
        String limited = limitSummary(candidate, limit, locale);
        boolean truncated = limited != null && !limited.equals(candidate);
        if ((incomplete || truncated) && log.isDebugEnabled()) {
            log.debug("Hierarchical summary quality: incomplete={}, truncated={}, limit={}",
                    incomplete, truncated, limit);
        }

        // 所有调用均成功后才提交，避免中间摘要污染 Trace。
        trace.setExtra(STRATEGY_LASTSUMMARY_KEY, limited);
        ChatMessage result = buildMessage(locale, limited);
        if (result == null) {
            return null;
        }
        if (truncated) {
            result.addMetadata(CompressionUtil.META_SUMMARY_TRUNCATED, 1);
        }
        if (incomplete) {
            result.addMetadata(CompressionUtil.META_SUMMARY_INCOMPLETE, 1);
        }
        return result;
    }

    /**
     * 整段对话模式生成摘要。
     * <ol>
     *   <li>原样：推理请求 + 摘要指令（复用提示词缓存）；强制压缩（刚被判超长）或估算放不下时跳过；</li>
     *   <li>截短：较早的工具输出保留头尾（最新一组不动）后再试；</li>
     * </ol>
     * 每次尝试中，模型没有写出文本或（内置指令时）缺必写节，会提醒一次。
     *
     * @return 摘要正文；null 表示应回退文本稿方式
     */
    private String summarizeConversation(ChatModel chatModel, ReActTrace trace, CompressionContext context,
                                         int limit, Locale locale) throws Throwable {
        List<ChatMessage> base = ReasonTask.buildRequestMessages(trace, context.getSystemPrompt(), context.getMessages());
        String instruction = AgentI18n.get(locale, AgentI18nKeys.COMPRESS_HIERARCHICAL_CONVERSATION_LEAD)
                + "\n\n" + instructionOf(locale, true);
        String nudge = AgentI18n.fmt(locale, AgentI18nKeys.COMPRESS_HIERARCHICAL_NUDGE,
                "position", AgentI18n.get(locale, AgentI18nKeys.COMPRESS_HIERARCHICAL_HEADING_POSITION),
                "next", AgentI18n.get(locale, AgentI18nKeys.COMPRESS_HIERARCHICAL_HEADING_NEXT));
        long window = context.getContextLength();
        long extra = (long) CompressionUtil.countTokens(instruction) + CompressionUtil.countTokens(nudge)
                + limit + CONVERSATION_OUTPUT_SLACK;

        // 1. 原样
        if (!context.isForce() && (window <= 0 || context.getRequestTokens() + extra <= window)) {
            try {
                return requestWithNudge(chatModel, trace, base, instruction, nudge, "full");
            } catch (Throwable e) {
                if (e instanceof Error || !CompressionUtil.isPromptTooLongError(e)) {
                    throw e;
                }
                log.warn("Hierarchical conversation-mode summary exceeds the context window, clip older tool outputs");
            }
        }

        // 2. 截短较早的工具输出
        int[] saved = new int[1];
        List<ChatMessage> clipped = clipOlderToolOutputs(base, locale, saved);
        if (clipped == null) {
            return null;
        }
        if (window > 0 && context.getRequestTokens() - saved[0] + extra > window) {
            return null;
        }
        try {
            return requestWithNudge(chatModel, trace, clipped, instruction, nudge, "clipped");
        } catch (Throwable e) {
            if (e instanceof Error || !CompressionUtil.isPromptTooLongError(e)) {
                throw e;
            }
            return null;
        }
    }

    private String requestWithNudge(ChatModel chatModel, ReActTrace trace, List<ChatMessage> base,
                                    String instruction, String nudge, String level) throws Throwable {
        List<ChatMessage> messages = new ArrayList<>(base);
        messages.add(ChatMessage.ofUser(instruction));
        String reply = callConversation(chatModel, trace, messages, level);
        if (Assert.isNotEmpty(reply) && (systemInstruction != null || hasRequiredSections(reply))) {
            return reply;
        }

        // 没写出文本（如去调工具）或缺必写节：提醒一次（前缀不变，仍可复用缓存）
        messages.add(ChatMessage.ofUser(nudge));
        String retry = callConversation(chatModel, trace, messages, level + "+nudge");
        if (Assert.isNotEmpty(retry)) {
            return retry;
        }
        return Assert.isNotEmpty(reply) ? reply : null;
    }

    private String callConversation(ChatModel chatModel, ReActTrace trace, List<ChatMessage> messages,
                                    String level) throws Throwable {
        ChatRequestDesc request = chatModel.prompt(messages)
                .options(o -> {
                    // 与推理请求相同的工具定义、模型选项与缓存控制（请求前缀一致才能命中提示词缓存）；
                    // 不加拦截器（避免触发审批、计数等副作用），不自动执行工具
                    ReasonTask.applyRequestOptions(trace, o);
                    o.agentName(HierarchicalCompressionStrategy.class.getSimpleName());
                    o.autoToolCall(false);
                });
        ChatResponse resp = CompressionUtil.callSummary(trace, request);

        if (resp == null) {
            return null;
        }
        CompressionUtil.addCompressionUsage(trace, resp);
        if (log.isDebugEnabled()) {
            AiUsage usage = resp.getUsage();
            log.debug("Hierarchical conversation-mode summary: level={}, promptTokens={}, cacheReadTokens={}",
                    level, usage == null ? -1 : usage.promptTokens(), usage == null ? -1 : usage.cacheReadInputTokens());
        }
        String content = resp.hasContent() ? resp.getContent() : null;
        if (content != null && CompressionUtil.isPromptTooLong(content)) {
            throw new IllegalStateException(content);
        }
        return content;
    }

    /**
     * 截短较早的工具输出（保留头尾）；最新一组（最后一条助手消息及其后）不动，只处理纯文本结果。
     *
     * @param saved 输出：估算节省的 Token 数
     * @return 截短后的新列表；没有可截短的返回 null
     */
    private static List<ChatMessage> clipOlderToolOutputs(List<ChatMessage> messages, Locale locale, int[] saved) {
        int newestStart = messages.size();
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof AssistantMessage) {
                newestStart = i;
                break;
            }
        }

        List<ChatMessage> result = new ArrayList<>(messages);
        boolean changed = false;
        for (int i = 0; i < newestStart; i++) {
            ChatMessage m = messages.get(i);
            if (!CompressionUtil.isObservation(m) || m.hasMetadata(AgentTrace.META_FIRST)
                    || m.hasMetadata(ContextCompressionInterceptor.META_COMPRESSED)) {
                continue;
            }
            String content = m.getContent();
            if (content == null) {
                continue;
            }
            int tokens = CompressionUtil.countTokens(content);
            if (tokens <= CONVERSATION_CLIP_TOKENS) {
                continue;
            }
            ChatMessage rebuilt = rebuildPlainText(m, CompressionUtil.truncateHeadTail(content, CONVERSATION_CLIP_TOKENS, locale));
            if (rebuilt != null) {
                result.set(i, rebuilt);
                saved[0] += tokens - CompressionUtil.countTokens(rebuilt.getContent());
                changed = true;
            }
        }
        return changed ? result : null;
    }

    private static ChatMessage rebuildPlainText(ChatMessage origin, String content) {
        if (origin instanceof ToolMessage) {
            ToolMessage tm = (ToolMessage) origin;
            if (!isPlainText(tm.getBlocks(), origin.getContent())) {
                return null;
            }
            return new ToolMessage(new ToolResult(content), tm.getName(), tm.getToolCallId(), tm.isReturnDirect());
        }
        if (origin instanceof UserMessage) {
            if (!isPlainText(((UserMessage) origin).getBlocks(), origin.getContent())) {
                return null;
            }
            return ChatMessage.ofUser(content);
        }
        return null;
    }

    private static boolean isPlainText(List<ContentBlock> blocks, String content) {
        return Assert.isEmpty(blocks) || (blocks.size() == 1 && blocks.get(0) instanceof TextBlock
                && Objects.equals(content, blocks.get(0).getContent()));
    }

    /**
     * 本次摘要的 Token 上限：策略配置与拦截器预算（扣除前缀）取小。
     * 让存下的滚动摘要与上下文里的一致，而不是存长版、上下文被拦截器再截一次。
     */
    private int effectiveSummaryLimit(ReActTrace trace, Locale locale) {
        int limit = maxSummaryLength;
        int budget = CompressionUtil.summaryBudgetOf(trace);
        if (budget > 0) {
            // 前缀 + 换行，再留少量余量（拼接处的分词可能与分别计数略有出入）
            int prefixTokens = CompressionUtil.countTokens(getSummaryPrefix(locale)) + 4;
            limit = Math.min(limit, Math.max(1, budget - prefixTokens));
        }
        return limit;
    }

    private String mergeWithSingleSplit(ChatModel chatModel, ReActTrace trace, String baseSummary,
                                        List<ChatMessage> history, CallBudget callBudget, int limit) throws Throwable {
        try {
            return mergeOnce(chatModel, trace, baseSummary, history, callBudget);
        } catch (Throwable e) {
            if (e instanceof Error) {
                throw e;
            }
            if (!CompressionUtil.isPromptTooLongError(e)) {
                throw e;
            }

            int splitAt = findSafeSplit(history);
            if (splitAt <= 0 || splitAt >= history.size()) {
                throw new IllegalStateException(
                        "An indivisible history group exceeds the model context window", e);
            }

            log.warn("PTL detected, split {} messages at {}; model calls are limited to {}",
                    history.size(), splitAt, MAX_MODEL_CALLS);

            // 固定两段式降级：先合并较旧分块，再以中间摘要合并较新分块；分块仍 PTL 时直接失败。
            // 中间摘要需 limitSummary 防止过长导致第二块 PTL；最终结果由 compress 统一截断。
            String intermediate = limitSummary(mergeOnce(chatModel, trace, baseSummary,
                    new ArrayList<>(history.subList(0, splitAt)), callBudget), limit, CompressionUtil.localeOf(trace));
            return mergeOnce(chatModel, trace, intermediate,
                    new ArrayList<>(history.subList(splitAt, history.size())), callBudget);
        }
    }

    private String mergeOnce(ChatModel chatModel, ReActTrace trace, String baseSummary,
                             List<ChatMessage> history, CallBudget callBudget) throws Throwable {
        Locale locale = CompressionUtil.localeOf(trace);
        String newHistoryText = CompressionUtil.formatMessages(
                history, CompressionUtil.DEFAULT_MAX_TOOL_RESULT_LENGTH, locale);
        if (Assert.isEmpty(newHistoryText)) {
            return baseSummary;
        }

        String userData = AgentI18n.fmt(locale, AgentI18nKeys.COMPRESS_HIERARCHICAL_USER_DATA,
                "summary", (baseSummary.isEmpty() ? AgentI18n.get(locale, AgentI18nKeys.COMPRESS_HIERARCHICAL_NO_SUMMARY) : baseSummary),
                "history", newHistoryText);
        String anchor = taskAnchorOf(trace);
        if (Assert.isNotEmpty(anchor)) {
            // 只读任务锚点放在最前（不进系统指令，自定义 systemInstruction 仍生效）
            userData = anchor + "\n\n" + userData;
        }
        String systemPrompt = getSystemInstruction(locale);

        callBudget.acquire();
        ChatRequestDesc request = chatModel.prompt(userData)
                .options(o -> {
                    o.httpCustomizeAdd(trace.getOptions().getModelOptions().httpCustomize());
                    o.agentName(HierarchicalCompressionStrategy.class.getSimpleName());
                    o.systemPrompt(systemPrompt);
                });
        ChatResponse resp = CompressionUtil.callSummary(trace, request);

        CompressionUtil.addCompressionUsage(trace, resp);
        if (resp == null || !resp.hasContent()) {
            throw new IllegalStateException("The LLM did not return");
        }

        String content = resp.getContent();
        if (CompressionUtil.isPromptTooLong(content)) {
            throw new IllegalStateException(content);
        }
        return content;
    }

    /**
     * 选择靠近中点的安全边界，避免拆开原生或文本形式的 Action 与其连续 Observation。
     */
    private int findSafeSplit(List<ChatMessage> history) {
        if (history == null || history.size() < 2) {
            return -1;
        }

        List<Integer> boundaries = new ArrayList<>();
        int index = 0;
        while (index < history.size()) {
            ChatMessage message = history.get(index);
            index++;
            if (message instanceof AssistantMessage
                    && isAction((AssistantMessage) message)) {
                while (index < history.size() && isObservation(history.get(index))) {
                    index++;
                }
            }
            if (index < history.size()) {
                boundaries.add(index);
            }
        }

        if (boundaries.isEmpty()) {
            return -1;
        }

        int target = history.size() / 2;
        int best = boundaries.get(0);
        for (Integer boundary : boundaries) {
            if (Math.abs(boundary - target) < Math.abs(best - target)) {
                best = boundary;
            }
        }
        return best;
    }

    private boolean isAction(AssistantMessage message) {
        if (Assert.isNotEmpty(message.getToolCalls())) {
            return true;
        }
        return CompressionUtil.isTextAction(message);
    }

    private boolean isObservation(ChatMessage message) {
        return CompressionUtil.isObservation(message);
    }

    /**
     * 摘要超长时保留头尾（使用 Token 计量，与拦截器一致）。
     * 结构化摘要的开头（目标、断点）与结尾（下一步）同样重要，只保留开头会丢掉“下一步”。
     */
    private String limitSummary(String summary, int limit, Locale locale) {
        if (summary == null) {
            return null;
        }
        return CompressionUtil.truncateHeadTail(summary, limit, locale);
    }

    private static class CallBudget {
        private final int maxCalls;
        private int usedCalls;

        private CallBudget(int maxCalls) {
            this.maxCalls = maxCalls;
        }

        private void acquire() {
            if (usedCalls >= maxCalls) {
                throw new CallBudgetExceededException();
            }
            usedCalls++;
        }
    }

    private static class CallBudgetExceededException extends IllegalStateException {
        private CallBudgetExceededException() {
            super("Hierarchical compression model call budget exhausted");
        }
    }

    private ChatMessage buildMessage(Locale locale, String content) {
        return CompressionUtil.buildCompressedMessage(getSummaryPrefix(locale), content);
    }
}