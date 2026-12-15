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

import org.noear.snack4.ONode;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.i18n.AgentI18n;
import org.noear.solon.ai.agent.i18n.AgentI18nKeys;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.AiUsage;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.trace.Metrics;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.ChatRequestDesc;
import org.noear.solon.ai.chat.ChatResponse;
import org.noear.solon.ai.chat.event.ChatEventType;
import org.noear.solon.ai.chat.content.AbsMedia;
import org.noear.solon.ai.chat.content.ContentBlock;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.ToolMessage;
import org.noear.solon.ai.chat.message.UserMessage;
import org.noear.solon.ai.chat.tool.ToolCall;
import org.noear.solon.ai.util.RetryTask;
import org.noear.solon.core.util.Assert;
import org.noear.solon.net.http.HttpResponseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 压缩策略公用工具类
 *
 * <p>消除各策略实现间重复的消息格式化与截断逻辑。
 * 所有策略统一通过此工具处理 ToolMessage 内容截断，确保行为一致。
 *
 * @author noear
 * @since 4.0.0
 */
public class CompressionUtil {
    private static final Logger log = LoggerFactory.getLogger(CompressionUtil.class);

    private static final int MAX_PTL_RETRIES = 3;

    /**
     * 默认 ToolMessage 内容截断长度（10,000 字符）
     *
     * @see #formatMessageForCompression(ChatMessage)
     */
    public static final int DEFAULT_MAX_TOOL_RESULT_LENGTH = 10000;

    /**
     * 工具调用内容的截断后缀标记（格式为 "... [truncated, N chars total]"）
     */
    public static final String TRUNCATION_SUFFIX = "... [truncated";

    /**
     * “无显著增量”标记的文案 key（各策略在系统指令中要求模型回复该标记）
     */
    private static final List<String> EMPTY_MARKER_KEYS = Collections.unmodifiableList(Arrays.asList(
            AgentI18nKeys.COMPRESS_LLM_EMPTY_MARKER,
            AgentI18nKeys.COMPRESS_KEYINFO_EMPTY_MARKER));

    /**
     * 获取执行轨迹的语言（trace 或 options 缺失时返回 null，即使用默认语言）
     *
     * @since 4.2
     */
    public static Locale localeOf(ReActTrace trace) {
        if (trace == null || trace.getOptions() == null) {
            return null;
        }
        return trace.getOptions().getLocale();
    }

    /**
     * 获取某个 key 在所有已知语言（内置、已使用、已登记、默认，以及指定语言）下的文案集合，用于跨语言识别
     *
     * <p>用户通过资源文件新增的语言（如 _ja）在首次使用后自动纳入识别，无需改代码。</p>
     *
     * @param locale 额外纳入的语言（可为 null）
     * @param key    文案 key
     * @since 4.2
     */
    public static Set<String> textsOfAllLocales(Locale locale, String key) {
        if (locale != null) {
            AgentI18n.registerLocale(locale);
        }
        return AgentI18n.textsOfAllLocales(key);
    }

    /**
     * 将消息格式化为供 LLM 压缩或归档用的文本行。
     * <p>使用 {@link #DEFAULT_MAX_TOOL_RESULT_LENGTH}（10000 字符）。
     *
     * @param msg 待格式化的消息
     * @return 格式化后的文本行，不会为 null
     */
    public static String formatMessageForCompression(ChatMessage msg) {
        return formatMessageForCompression(msg, DEFAULT_MAX_TOOL_RESULT_LENGTH);
    }

    /**
     * 将消息格式化为供 LLM 压缩或归档用的文本行。
     * <p>工具调用参数完整保留，工具结果按阈值截断，统一序列化为文本行格式。
     * <ul>
     *     <li>Assistant(thinking + text + tool_calls) → 分别输出 {@code [Thought]}、{@code [Text]}、{@code [Action]}</li>
     *     <li>Assistant(only tool_calls) → {@code "[Action]: 调用工具 <name>，参数: <args>"}</li>
     *     <li>ToolMessage → {@code "[Observation]: 得到结果 <content>"}（超长内容自动截断）</li>
     *     <li>其它消息 → {@code "<role>: <content>"}</li>
     * </ul>
     *
     * @param msg                 待格式化的消息
     * @param maxToolResultLength ToolMessage 内容截断的最大字符数
     * @return 格式化后的文本行，不会为 null
     */
    public static String formatMessageForCompression(ChatMessage msg, int maxToolResultLength) {
        return formatMessageForCompression(msg, maxToolResultLength, null);
    }

    /**
     * 将消息格式化为供 LLM 压缩或归档用的文本行（按语言输出动作/结果描述）。
     *
     * @param msg                 待格式化的消息
     * @param maxToolResultLength ToolMessage 内容截断的最大字符数
     * @param locale              语言（null 时使用默认语言）
     * @return 格式化后的文本行，不会为 null
     * @since 4.2
     */
    public static String formatMessageForCompression(ChatMessage msg, int maxToolResultLength, Locale locale) {
        if (msg instanceof AssistantMessage) {
            AssistantMessage am = (AssistantMessage) msg;
            StringBuilder sb = new StringBuilder();
            // thinking、正文与工具调用是三个独立语义通道，压缩输入必须分别保留。
            if (Assert.isNotEmpty(am.getThinking())) {
                sb.append("[Thought]: ").append(am.getThinking());
            }
            if (Assert.isNotEmpty(am.getText())) {
                if (sb.length() > 0) sb.append('\n');
                sb.append("[Text]: ").append(am.getText());
            }
            // 保留所有工具调用及其完整参数
            if (Assert.isNotEmpty(am.getToolCalls())) {
                for (ToolCall tc : am.getToolCalls()) {
                    if (sb.length() > 0) sb.append('\n');
                    String name = tc.getName() != null ? tc.getName() : "";
                    String args = tc.getArgumentsStr() != null ? tc.getArgumentsStr() : "";
                    sb.append(AgentI18n.fmt(locale, AgentI18nKeys.COMPRESS_UTIL_ACTION, "tool", name));
                    if (!args.isEmpty()) {
                        sb.append(AgentI18n.fmt(locale, AgentI18nKeys.COMPRESS_UTIL_ACTION_ARGS, "args", args));
                    }
                }
            }
            // 来源同样属于可跨模型理解的语义；以确定性文本侧车进入摘要输入，避免整段压缩时静默丢失。
            for (org.noear.solon.ai.chat.source.SearchResult source : am.resolveSearchResults()) {
                if (source == null) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append("[Source]");
                if (source.getTitle() != null) sb.append(" title=").append(source.getTitle());
                if (source.getUrl() != null) sb.append(" url=").append(source.getUrl());
                if (source.getSnippet() != null) sb.append(" snippet=").append(source.getSnippet());
            }
            if (Assert.isNotEmpty(am.getCitations())) {
                for (org.noear.solon.ai.chat.source.Citation citation : am.getCitations()) {
                    if (citation == null) continue;
                    if (sb.length() > 0) sb.append('\n');
                    sb.append("[Citation]");
                    if (citation.getTitle() != null) sb.append(" title=").append(citation.getTitle());
                    if (citation.getUrl() != null) sb.append(" url=").append(citation.getUrl());
                    if (citation.getCitedText() != null) sb.append(" text=").append(citation.getCitedText());
                }
            }
            if (sb.length() > 0) {
                return sb.toString();
            }
        }
        if (msg instanceof ToolMessage) {
            String content = msg.getContent();
            if (content != null && content.length() > maxToolResultLength) {
                int totalLen = content.length();
                content = content.substring(0, maxToolResultLength) + TRUNCATION_SUFFIX + ", " + totalLen + " chars total]";
            }
            return withMediaNotes(AgentI18n.fmt(locale, AgentI18nKeys.COMPRESS_UTIL_OBSERVATION, "content", content),
                    ((ToolMessage) msg).getBlocks());
        }
        String line = msg.getRole().name() + ": " + msg.getContent();
        if (msg instanceof UserMessage) {
            return withMediaNotes(line, ((UserMessage) msg).getBlocks());
        }
        return line;
    }

    /**
     * 摘要输入只有文本：用户附件与工具结果里的媒体各追加一行 {@code [Attached <mime>: <path>]}，
     * 摘要里才留得住“这里曾有一张图”以及重新读取用的路径
     */
    private static String withMediaNotes(String line, List<ContentBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return line;
        }
        StringBuilder sb = null;
        for (ContentBlock block : blocks) {
            if (block instanceof AbsMedia) {
                AbsMedia<?> media = (AbsMedia<?>) block;
                if (sb == null) {
                    sb = new StringBuilder(line);
                }
                sb.append("\n[Attached ").append(Assert.isEmpty(media.getMimeType()) ? "media" : media.getMimeType());
                if (Assert.isNotEmpty(media.getFilePath())) {
                    sb.append(": ").append(media.getFilePath());
                }
                sb.append(']');
            }
        }
        return sb == null ? line : sb.toString();
    }

    /**
     * 将多条消息拼接为压缩用的文本块。
     *
     * @param messages 消息列表
     * @return 拼接后的文本，如全部为空则返回空字符串
     */
    public static String formatMessages(Iterable<ChatMessage> messages) {
        return formatMessages(messages, DEFAULT_MAX_TOOL_RESULT_LENGTH);
    }

    /**
     * 将多条消息拼接为压缩用的文本块。
     *
     * @param messages            消息列表
     * @param maxToolResultLength ToolMessage 截断长度
     * @return 拼接后的文本，如全部为空则返回空字符串
     */
    public static String formatMessages(Iterable<ChatMessage> messages, int maxToolResultLength) {
        return formatMessages(messages, maxToolResultLength, null);
    }

    /**
     * 将多条消息拼接为压缩用的文本块（按语言输出动作/结果描述）。
     *
     * @param messages            消息列表
     * @param maxToolResultLength ToolMessage 截断长度
     * @param locale              语言（null 时使用默认语言）
     * @return 拼接后的文本，如全部为空则返回空字符串
     * @since 4.2
     */
    public static String formatMessages(Iterable<ChatMessage> messages, int maxToolResultLength, Locale locale) {
        StringBuilder buf = new StringBuilder(1024);
        for (ChatMessage m : messages) {
            String line = formatMessageForCompression(m, maxToolResultLength, locale);
            if (line != null) {
                if (buf.length() > 0) {
                    buf.append('\n');
                }
                buf.append(line);
            }
        }
        return buf.toString();
    }

    /**
     * 检查压缩策略的 LLM 返回结果是否标记为"无显著增量"。
     * <p>当前支持以下标记（trim 后完全匹配；同时识别所有内置语言）：
     * <ul>
     *     <li>{@code (无显著进度)} / {@code (No significant progress)} — LLMCompressionStrategy 使用</li>
     *     <li>{@code (无关键增量)} / {@code (No key delta)} — KeyInfoExtractionStrategy 使用</li>
     * </ul>
     *
     * @param summary LLM 返回的摘要文本
     * @return true 表示无显著增量，应丢弃该结果
     */
    public static boolean isEmptySummary(String summary) {
        return isEmptySummary(summary, null);
    }

    /**
     * 检查压缩策略的 LLM 返回结果是否标记为"无显著增量"（识别所有内置语言，以及指定语言）。
     *
     * @param summary LLM 返回的摘要文本
     * @param locale  额外纳入识别的语言（可为 null）
     * @return true 表示无显著增量，应丢弃该结果
     * @since 4.2
     */
    public static boolean isEmptySummary(String summary, Locale locale) {
        if (Assert.isEmpty(summary)) {
            return true;
        }
        String trimmed = summary.trim();
        for (String key : EMPTY_MARKER_KEYS) {
            if (textsOfAllLocales(locale, key).contains(trimmed)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 检测 LLM 返回结果是否为 Prompt-Too-Long 错误。
     * <p>当压缩策略调用 LLM 的结果文本以 "prompt is too long" 开头时，
     * 说明待压缩的消息段本身过大导致 LLM 调用失败，需要进行范围收窄后重试。
     *
     * @param response LLM 返回的文本
     * @return true 表示需要 PTL 重试
     * @since 4.0.0
     */
    public static boolean isPromptTooLong(String response) {
        return response != null
                && response.length() >= "prompt is too long".length()
                && Character.toLowerCase(response.charAt(0)) == 'p'
                && response.regionMatches(true, 0, "prompt is too long", 0, "prompt is too long".length());
    }

    /**
     * 检测异常是否为 Prompt-Too-Long 错误。
     * <p>PTL 错误在大多数 LLM 提供商中以 API 异常形式抛出，
     * 而非 LLM 返回内容文本。此方法遍历异常链检查是否包含 PTL 相关关键词。
     * <p>支持的关键词（不区分大小写）：
     * <ul>
     *     <li>{@code prompt is too long}</li>
     *     <li>{@code context length}</li>
     *     <li>{@code context_length_exceeded}</li>
     *     <li>{@code maximum context}</li>
     *     <li>{@code maximum input length}</li>
     *     <li>{@code too many tokens}</li>
     *     <li>{@code input_too_long}</li>
     *     <li>{@code request_too_large}</li>
     *     <li>{@code context window}</li>
     * </ul>
     *
     * @param e 待检测的异常
     * @return true 表示是 PTL 错误，可进行范围收窄后重试
     * @since 4.0.0
     */
    public static boolean isPromptTooLongError(Throwable e) {
        if (e == null) return false;
        Throwable current = e;
        while (current != null) {
            // 流式 HTTP 400 的异常消息只有状态行，错误码在已缓存的响应体中。
            if (current instanceof HttpResponseException) {
                HttpResponseException http = (HttpResponseException) current;
                if (http.code() == 400) {
                    return isContextLimitBody(http.bodyBytes());
                }
            }

            String msg = current.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (lower.contains("prompt is too long")
                        || lower.contains("context length")
                        || lower.contains("context_length_exceeded")
                        || lower.contains("maximum context")
                        || lower.contains("maximum input length")
                        || lower.contains("too many tokens")
                        || lower.contains("input_too_long")
                        || lower.contains("request_too_large")
                        || lower.contains("context window")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean isContextLimitBody(byte[] body) {
        // 只认明确的结构化错误码，不能因提示文字或回显的请求含关键词就重放普通 400。
        if (body == null || body.length == 0 || body.length > 65536) {
            return false;
        }

        try {
            ONode error = ONode.ofJson(new String(body, StandardCharsets.UTF_8)).get("error");
            String code = error.get("code").getString();
            return "context_length_exceeded".equals(code) || "input_too_long".equals(code)
                    || "context_length_exceeded".equals(error.get("type").getString());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** 压缩请求沿用本轮的传输方式；仅取终态，不向用户转发摘要片段。 */
    static ChatResponse callSummary(ReActTrace trace, ChatRequestDesc request) throws IOException {
        if (trace == null || !trace.hasStreamSink()) {
            return request.call();
        }

        return request.stream()
                .takeUntil(event -> trace.isStreamCancelled() || trace.isCancelled())
                .filter(event -> event.is(ChatEventType.RESPONSE_END))
                .map(event -> event.getResponse())
                .blockLast();
    }

    /**
     * 判断 AssistantMessage 是否包含 ReAct 文本格式的 Action（即内容中包含 "Action:" 标记）。
     * <p>统一 {@link HierarchicalCompressionStrategy} 与 {@link ContextCompressionInterceptor} 中的重复判断逻辑。
     * 注意：此方法仅检查文本内容，不检查 {@code toolCalls}。
     *
     * @param message 待判断的消息
     * @return true 表示消息文本中包含 Action 标记
     * @since 4.0.0
     */
    public static boolean isTextAction(AssistantMessage message) {
        String content = message.getText();
        if (content == null) {
            return false;
        }
        int actionIdx = content.indexOf("Action:");
        return actionIdx >= 0 && actionIdx + "Action:".length() < content.length();
    }

    /**
     * 创建压缩结果消息（带 {@code META_COMPRESSED} 标记）。
     *
     * @param prefix  消息前缀（如 "--- [执行进度总结] ---"）
     * @param content 压缩结果正文
     * @return 标记后的 UserMessage，若 content 为空则返回 null
     */
    public static ChatMessage buildCompressedMessage(String prefix, String content) {
        if (Assert.isEmpty(content)) {
            return null;
        }
        String text;
        if (Assert.isEmpty(prefix)) {
            text = content;
        } else {
            text = prefix + "\n" + content;
        }
        return ChatMessage.ofUser(text)
                .addMetadata(ContextCompressionInterceptor.META_COMPRESSED, 1);
    }

    /**
     * 判断消息是否为工具结果或 Observation。
     * <p>统一各策略实现和拦截器中的重复判断逻辑。
     *
     * @param msg 待判断的消息
     * @return true 表示是工具输出消息
     * @since 4.0.0
     */
    public static boolean isObservation(ChatMessage msg) {
        return msg instanceof ToolMessage || isTextObservation(msg);
    }

    /**
     * 判断 UserMessage 是否为 Observation 文本（以 "Observation:" 开头）。
     *
     * @param msg 待判断的消息
     * @return true 表示是文本格式的 Observation
     * @since 4.0.0
     */
    public static boolean isTextObservation(ChatMessage msg) {
        return msg instanceof org.noear.solon.ai.chat.message.UserMessage
                && msg.getContent() != null
                && msg.getContent().startsWith("Observation:");
    }

    /**
     * PTL 缩批时保留 META_COMPRESSED 摘要消息，仅裁剪普通历史，并执行工具原子对边界对齐。
     *
     * <p>旧摘要承载更早历史，PTL 缩批只能淘汰新增历史，不能把滚动摘要一起丢掉。
     * 裁剪点会通过 {@link #alignToConversationBoundary} 对齐到工具调用组边界，
     * 避免拆散 Assistant(tool_calls) 与其 ToolMessage 结果。
     *
     * @param messages 待缩减的消息列表
     * @return 缩减后的消息列表，若无法进一步缩减则返回 null
     * @since 4.0.0
     */
    public static List<ChatMessage> reduceBatchPreservingSummaries(List<ChatMessage> messages) {
        List<ChatMessage> summaries = new ArrayList<>();
        List<ChatMessage> history = new ArrayList<>();
        for (ChatMessage message : messages) {
            if (message.hasMetadata(ContextCompressionInterceptor.META_COMPRESSED)) {
                summaries.add(message);
            } else {
                history.add(message);
            }
        }

        if (history.size() <= 1) {
            return null;
        }

        int targetStart = history.size() / 2;
        int reducedStart = alignToConversationBoundary(history, targetStart);
        if (reducedStart <= 0) {
            // 中点落在首个工具组内时，向前对齐会得到 0；此时应删除完整首组，
            // 而不是误判为没有安全边界。
            reducedStart = findFirstAtomicGroupEnd(history);
        }
        if (reducedStart <= 0 || reducedStart >= history.size()) {
            return null;
        }

        List<ChatMessage> reduced = new ArrayList<>(summaries.size() + history.size() - reducedStart);
        reduced.addAll(summaries);
        reduced.addAll(history.subList(reducedStart, history.size()));
        return reduced;
    }

    /**
     * 将摘要输入的裁剪点对齐到工具调用组边界。
     * 当裁剪点落在连续 ToolMessage/Observation 中时，向前找到其源头 Assistant(tool_calls)。
     * 普通消息不需要额外调整，保留最近半段历史的策略不变。
     *
     * @param messages 消息列表
     * @param start    裁剪点
     * @return 对齐后的裁剪点
     * @since 4.0.0
     */
    public static int alignToConversationBoundary(List<ChatMessage> messages, int start) {
        if (start <= 0 || start >= messages.size()) {
            return start;
        }

        ChatMessage atStart = messages.get(start);
        if (!(atStart instanceof ToolMessage) && !isObservation(atStart)) {
            return start;
        }

        for (int i = start - 1; i >= 0; i--) {
            ChatMessage previous = messages.get(i);
            if (previous instanceof AssistantMessage
                    && Assert.isNotEmpty(((AssistantMessage) previous).getToolCalls())) {
                return i;
            }
            if (!(previous instanceof ToolMessage) && !isObservation(previous)) {
                break;
            }
        }

        // 没有可配对的 Assistant 时，保持原边界；主压缩器会在写回前清理孤立工具结果。
        return start;
    }

    /**
     * 查找第一个完整的工具调用原子组的结束位置。
     * <p>从消息列表开头开始，找到第一个 Assistant(tool_calls) 及其后续连续
     * ToolMessage/Observation 的结束位置。
     *
     * @param messages 消息列表
     * @return 结束位置；若头部不是工具调用则返回 -1
     * @since 4.0.0
     */
    public static int findFirstAtomicGroupEnd(List<ChatMessage> messages) {
        if (messages.isEmpty() || !(messages.get(0) instanceof AssistantMessage)
                || Assert.isEmpty(((AssistantMessage) messages.get(0)).getToolCalls())) {
            return -1;
        }

        int end = 1;
        while (end < messages.size()
                && (messages.get(end) instanceof ToolMessage || isObservation(messages.get(end)))) {
            end++;
        }
        return end;
    }

    private static final com.knuddels.jtokkit.api.Encoding ENCODING =
            com.knuddels.jtokkit.Encodings.newDefaultEncodingRegistry()
                    .getEncodingForModel(com.knuddels.jtokkit.api.ModelType.GPT_4O);

    /**
     * 获取共享的 Encoding 实例（GPT-4o 编码器）。
     * <p>供拦截器及其他需要直接调用 {@code countTokens} 的类复用，避免重复加载编码注册表。
     *
     * @return 共享的 Encoding 实例
     * @since 4.0.0
     */
    public static com.knuddels.jtokkit.api.Encoding getEncoding() {
        return ENCODING;
    }

    /**
     * 估算文本的 Token 数量（使用 GPT-4o 编码器，对主流模型偏差 <5%）。
     *
     * @param text 待估算的文本
     * @return Token 数量；null 或空文本返回 0
     * @since 4.0.0
     */
    public static int countTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return ENCODING.countTokens(text);
    }

    /**
     * 任务锚点默认 Token 上限
     *
     * @since 4.3.0
     */
    public static final int DEFAULT_TASK_ANCHOR_MAX_TOKENS = 1000;

    /** 锚点里最多附上的之前轮次用户请求条数 */
    private static final int MAX_PREVIOUS_REQUESTS = 3;
    /** 剩余预算低于该值时不再附上之前的请求（截得太短反而误导） */
    private static final int MIN_PREVIOUS_REQUEST_TOKENS = 32;

    /**
     * 为摘要模型构建只读的任务锚点段落（gitee IKZUUD）。
     * <p>摘要模型只拿到过期历史时不知道“当前在做什么”，分不清哪些信息重要，容易去抄读过的文档和目录清单。
     * 本轮任务优先取 {@link ReActTrace#getOriginalPrompt()} 里的用户消息，取不到时取工作记忆里属于本轮
     * （{@code META_RUN_ID} 与当前 runId 一致）的初心用户消息。预算有剩余时，再从新到旧附上最多
     * {@value #MAX_PREVIOUS_REQUESTS} 条之前轮次的用户请求（加载的会话历史里的初心用户消息，不含助手回复），
     * “继续”“改一下”这类要靠上文才能理解的请求因此自然有上下文，不需要判断“什么算短请求”。
     * 本轮任务优先占用预算，总量不超过 maxTokens。只取文本，媒体只留附件说明；超长按头尾截断。</p>
     *
     * @param trace     执行轨迹（可为 null）
     * @param maxTokens 任务原文（含之前的请求）的 Token 上限
     * @return 锚点段落；无任务可取时返回空字符串（不抛异常）
     * @since 4.3.0
     */
    public static String taskAnchor(ReActTrace trace, int maxTokens) {
        if (trace == null || maxTokens <= 0) {
            return "";
        }
        try {
            Locale locale = localeOf(trace);
            List<ChatMessage> memory = trace.getWorkingMemory() == null
                    ? Collections.emptyList() : trace.getWorkingMemory().getMessages();

            List<ChatMessage> current = new ArrayList<>();
            if (trace.getOriginalPrompt() != null) {
                for (ChatMessage m : trace.getOriginalPrompt().getMessages()) {
                    if (m instanceof UserMessage) {
                        current.add(m);
                    }
                }
            }
            String runId = trace.getRunId();
            if (current.isEmpty() && runId != null) {
                for (ChatMessage m : memory) {
                    if (m instanceof UserMessage && m.hasMetadata(AgentTrace.META_FIRST)
                            && runId.equals(m.getMetadataAs(AgentTrace.META_RUN_ID))) {
                        current.add(m);
                    }
                }
            }

            String task = userText(current);
            if (Assert.isEmpty(task)) {
                return "";
            }

            // 本轮任务优先占预算
            task = truncateHeadTail(task, maxTokens, locale);
            int remaining = maxTokens - countTokens(task);

            // 剩余预算从新到旧附上之前轮次的用户请求（加载的会话历史里的初心用户消息）
            Set<ChatMessage> currentSet = Collections.newSetFromMap(new IdentityHashMap<>());
            currentSet.addAll(current);
            // 标签与换行也要算进预算
            int labelTokens = countTokens(AgentI18n.fmt(locale, AgentI18nKeys.COMPRESS_UTIL_PREVIOUS_REQUEST,
                    "request", "")) + 1;
            List<String> previous = new ArrayList<>();
            for (int i = memory.size() - 1; i >= 0 && previous.size() < MAX_PREVIOUS_REQUESTS; i--) {
                ChatMessage m = memory.get(i);
                if (!(m instanceof UserMessage) || !m.hasMetadata(AgentTrace.META_FIRST) || currentSet.contains(m)) {
                    continue;
                }
                String text = userText(Collections.singletonList(m));
                if (Assert.isEmpty(text) || text.equals(task)) {
                    continue;
                }
                int room = remaining - labelTokens;
                if (room < MIN_PREVIOUS_REQUEST_TOKENS) {
                    break;
                }
                text = truncateHeadTail(text, room, locale);
                previous.add(AgentI18n.fmt(locale, AgentI18nKeys.COMPRESS_UTIL_PREVIOUS_REQUEST, "request", text));
                remaining -= countTokens(text) + labelTokens;
            }

            StringBuilder buf = new StringBuilder();
            for (int i = previous.size() - 1; i >= 0; i--) {
                buf.append(previous.get(i)).append('\n');
            }
            buf.append(task);
            return AgentI18n.fmt(locale, AgentI18nKeys.COMPRESS_UTIL_TASK_ANCHOR, "task", buf.toString());
        } catch (RuntimeException e) {
            log.debug("Failed to build task anchor for compression", e);
            return "";
        }
    }

    /** 用户消息文本（媒体只留附件说明，不带 base64） */
    private static String userText(List<ChatMessage> messages) {
        StringBuilder buf = new StringBuilder();
        for (ChatMessage m : messages) {
            String content = m.getContent() == null ? "" : m.getContent();
            String line = m instanceof UserMessage
                    ? withMediaNotes(content, ((UserMessage) m).getBlocks())
                    : content;
            if (Assert.isNotEmpty(line)) {
                if (buf.length() > 0) {
                    buf.append('\n');
                }
                buf.append(line);
            }
        }
        return buf.toString().trim();
    }

    /**
     * 按“之前的摘要 + 新历史”分段格式化待压缩消息：带 {@code META_COMPRESSED} 的旧压缩消息单独成段，
     * 避免模型把上一代摘要当作新历史再提取一遍。
     *
     * @return [之前的摘要段落（可能为空）, 新历史文本（可能为空）]
     */
    static String[] formatWithPreviousSummary(List<ChatMessage> messages, int maxToolResultLength, Locale locale) {
        StringBuilder summaries = new StringBuilder();
        List<ChatMessage> history = new ArrayList<>(messages.size());
        for (ChatMessage m : messages) {
            if (m.hasMetadata(ContextCompressionInterceptor.META_COMPRESSED)) {
                if (Assert.isNotEmpty(m.getContent())) {
                    if (summaries.length() > 0) {
                        summaries.append("\n\n");
                    }
                    summaries.append(m.getContent());
                }
            } else {
                history.add(m);
            }
        }
        String previous = summaries.length() == 0 ? ""
                : AgentI18n.fmt(locale, AgentI18nKeys.COMPRESS_UTIL_PREVIOUS_SUMMARY, "summary", summaries.toString());
        return new String[]{previous, formatMessages(history, maxToolResultLength, locale)};
    }

    /**
     * 拦截器分配给本次压缩结果的 Token 预算（在调用策略期间写入 trace extras，调用结束即清除）。
     * <p>策略可据此把自身摘要限长收紧到拦截器预算以内，避免再被拦截器截断；取不到时按策略自身配置。</p>
     *
     * @since 4.3.0
     */
    public static final String SUMMARY_BUDGET_KEY = "agent:compress:summary_budget";

    /**
     * 摘要消息元数据：摘要在策略或拦截器处被截断过（用于压缩指标，不发送给模型）
     *
     * @since 4.3.0
     */
    public static final String META_SUMMARY_TRUNCATED = "_summaryTruncated";

    /**
     * 摘要消息元数据：摘要缺少内置模板要求的必写节（如“当前断点”“下一步”；用于压缩指标，不发送给模型）
     *
     * @since 4.3.0
     */
    public static final String META_SUMMARY_INCOMPLETE = "_summaryIncomplete";

    /**
     * 获取拦截器分配的摘要 Token 预算
     *
     * @param trace 执行轨迹（可为 null）
     * @return 预算；未分配（如直接调用策略）时返回 0
     * @since 4.3.0
     */
    public static int summaryBudgetOf(ReActTrace trace) {
        if (trace == null) {
            return 0;
        }
        Object val = trace.getExtra(SUMMARY_BUDGET_KEY);
        if (val instanceof Number) {
            return Math.max(0, ((Number) val).intValue());
        }
        return 0;
    }

    /**
     * 本次压缩期间摘要请求用量的累加器（压缩开始时写入 trace extras，结束时移除）。
     *
     * <p>只由 {@link #addCompressionUsage(ReActTrace, ChatResponse)} 这条路径写入，因此精确等于
     * 摘要请求的用量，不受压缩期间其它模型调用影响。与 {@link #SUMMARY_BUDGET_KEY} 同一机制：
     * 不改策略接口，经 trace extras 传递给策略侧。</p>
     *
     * @since 4.3.0
     */
    public static final String SUMMARY_USAGE_KEY = "agent:compress:summary_usage";

    /**
     * 记录一次摘要请求的真实用量。
     *
     * <p>摘要请求也是模型调用、同样计费（整段对话模式下输入可达整段上下文），不计入会让
     * {@link Metrics} 偏低，基于它做的预算与看板都会少算。所以两处都记：轨迹主指标（计费口径），
     * 以及本次压缩的摘要用量累加器（{@link #SUMMARY_USAGE_KEY}，事件口径）。</p>
     *
     * <p>一次压缩最多调用模型数次，每次拿到响应的调用各记一笔；抛异常的尝试没有响应、拿不到用量，
     * 不记。服务端以内容形式返回的超长提示（PTL）也是有响应的一次真实调用，照记。</p>
     *
     * @param trace 执行轨迹（可为 null，如直接调用策略时）
     * @param resp  摘要请求的响应（可为 null）
     * @since 4.3.0
     */
    public static void addCompressionUsage(ReActTrace trace, ChatResponse resp) {
        if (trace == null || resp == null) {
            return;
        }
        AiUsage usage = resp.getUsage();
        if (usage == null) {
            return;
        }

        Metrics metrics = trace.getMetrics();
        if (metrics != null) {
            metrics.addUsage(usage);
        }

        // 事件口径：只累加摘要请求（压缩外的调用不会走到这里）
        Object acc = trace.getExtra(SUMMARY_USAGE_KEY);
        if (acc instanceof Metrics) {
            ((Metrics) acc).addUsage(usage);
        }
    }

    /**
     * 将文本按 Token 预算做头尾保留截断（中间插入按语言的截断占位）。
     * <p>结构化摘要的开头（目标、断点）与结尾（下一步）同样重要，只保留开头会丢掉“下一步”。
     * 以字符切分逼近，再用编码器精确收敛，确保结果不超过 tokenBudget。</p>
     *
     * @param text        待截断文本
     * @param tokenBudget Token 上限
     * @param locale      占位文案语言（null 时使用默认语言）
     * @return 截断后的文本；未超限时原样返回
     * @since 4.3.0
     */
    public static String truncateHeadTail(String text, int tokenBudget, Locale locale) {
        if (text == null || ENCODING.countTokens(text) <= tokenBudget) {
            return text;
        }

        String marker = "\n" + AgentI18n.get(locale, AgentI18nKeys.COMPRESS_INTERCEPTOR_TRUNCATED) + "\n";
        int markerTokens = ENCODING.countTokens(marker);
        if (markerTokens > tokenBudget) {
            String shortMarker = AgentI18n.get(locale, AgentI18nKeys.COMPRESS_INTERCEPTOR_TRUNCATED_SHORT);
            while (!shortMarker.isEmpty() && ENCODING.countTokens(shortMarker) > tokenBudget) {
                shortMarker = shortMarker.substring(0, shortMarker.length() - 1);
            }
            return shortMarker;
        }
        int budget = tokenBudget - markerTokens;
        int headTokens = budget / 2;
        int tailTokens = budget - headTokens;

        // 字符与 Token 的经验比例因语言而异（英文约 4、CJK 接近 1~2），
        // 故初始字符上界取较宽的 4 倍估算作为起点，再由编码器精确收敛。
        int headChars = Math.min(text.length(), headTokens * 4);
        int tailChars = Math.min(text.length() - headChars, tailTokens * 4);

        String head = shrinkToTokenBudget(text.substring(0, headChars), headTokens, true);
        String tail = shrinkToTokenBudget(text.substring(text.length() - tailChars), tailTokens, false);

        return head + marker + tail;
    }

    /**
     * 将文本按“每次保留 90%”的对称节奏逐步收敛至不超过 tokenBudget。
     *
     * @param keepHead true 保留头部（从尾部裁剪），false 保留尾部（从头部裁剪）
     */
    private static String shrinkToTokenBudget(String text, int tokenBudget, boolean keepHead) {
        while (text.length() > 0 && ENCODING.countTokens(text) > tokenBudget) {
            // 对称节奏：每次保留 90%（至少裁剪 1 字符），防止无法前进。
            int newLen = Math.max(0, Math.min(text.length() - 1, text.length() * 9 / 10));
            text = keepHead ? text.substring(0, newLen)
                    : text.substring(text.length() - newLen);
        }
        return text;
    }

    /**
     * PTL 重试循环模板方法。
     *
     * <p>将 {@link org.noear.solon.ai.agent.react.intercept.compress.LLMCompressionStrategy}
     * 和 {@link org.noear.solon.ai.agent.react.intercept.compress.KeyInfoExtractionStrategy}
     * 中重复的 compressWithPTLRetry 逻辑抽取为公用方法。差异部分（用户数据模板、
     * 系统指令、代理名称）通过参数传入。
     *
     * <p>当待压缩历史过大导致 LLM 调用失败（返回 prompt is too long）时，
     * 逐步丢弃最旧的消息缩小范围后重试，最多重试 {@value #MAX_PTL_RETRIES} 次。
     *
     * @param chatModel            聊天模型
     * @param maxRetries           普通调用重试次数
     * @param filtered             待压缩的消息列表（已过滤初心）
     * @param systemInstruction    系统指令
     * @param agentName            代理名称（用于 options）
     * @param maxToolResultLength  ToolMessage 截断长度
     * @param userDataPrefix       用户数据前缀（位于格式化历史之前）
     * @param userDataSuffix       用户数据后缀（位于格式化历史之后，含最终指令）
     * @return LLM 返回的汇总文本；PTL 重试耗尽或其他失败时返回 null
     * @throws InterruptedException 线程中断
     * @since 4.0.0
     */
    public static String compressWithPTLRetry(ChatModel chatModel,
                                              int maxRetries,
                                              ReActTrace trace,
                                              List<ChatMessage> filtered,
                                              String systemInstruction,
                                              String agentName,
                                              int maxToolResultLength,
                                              String userDataPrefix,
                                              String userDataSuffix) throws InterruptedException {
        return compressWithPTLRetry(chatModel, maxRetries, trace, filtered, systemInstruction, agentName,
                maxToolResultLength, null, userDataPrefix, userDataSuffix);
    }

    /**
     * PTL 重试循环模板方法（可带前置段落，如任务锚点）。
     * <p>待压缩消息中的旧压缩消息（{@code META_COMPRESSED}）单独列为“之前的摘要”，不与新历史混在一起。
     * 拼接顺序：leading → 之前的摘要 → userDataPrefix + 新历史 → userDataSuffix。</p>
     *
     * @param leading 前置段落（可为 null 或空）
     * @since 4.3.0
     */
    public static String compressWithPTLRetry(ChatModel chatModel,
                                              int maxRetries,
                                              ReActTrace trace,
                                              List<ChatMessage> filtered,
                                              String systemInstruction,
                                              String agentName,
                                              int maxToolResultLength,
                                              String leading,
                                              String userDataPrefix,
                                              String userDataSuffix) throws InterruptedException {
        List<ChatMessage> currentBatch = filtered;

        for (int ptlAttempt = 0; ptlAttempt <= MAX_PTL_RETRIES; ptlAttempt++) {
            final List<ChatMessage> batch = currentBatch;

            String[] parts = formatWithPreviousSummary(batch, maxToolResultLength, localeOf(trace));
            String previousSummary = parts[0];
            String newHistoryText = parts[1];
            if (Assert.isEmpty(newHistoryText) && Assert.isEmpty(previousSummary)) return null;

            StringBuilder head = new StringBuilder();
            if (Assert.isNotEmpty(leading)) {
                head.append(leading).append("\n\n");
            }
            if (Assert.isNotEmpty(previousSummary)) {
                head.append(previousSummary).append("\n\n");
            }
            String userData = head + userDataPrefix + newHistoryText + userDataSuffix;

            String summary;
            try {
                summary = new RetryTask()
                        .maxRetries(Math.max(1, maxRetries))
                        .retryIf(e -> !(isPromptTooLongError(e)
                                || e instanceof Error
                                || e instanceof InterruptedException
                                || e.getCause() instanceof InterruptedException))
                        .callWithRetry(() -> {
                            ChatRequestDesc request = chatModel.prompt(userData)
                                    .options(o -> {
                                        o.httpCustomizeAdd(trace.getOptions().getModelOptions().httpCustomize());
                                        o.agentName(agentName);
                                        o.systemPrompt(systemInstruction);
                                    });
                            ChatResponse resp = callSummary(trace, request);

                            CompressionUtil.addCompressionUsage(trace, resp);
                            if (resp != null && resp.hasContent()) {
                                return resp.getContent();
                            } else {
                                throw new IllegalStateException("The LLM did not return");
                            }
                        });
            } catch (Throwable e) {
                // PTL 可能以 API 异常形式抛出（而非 LLM 返回内容文本）
                if (isPromptTooLongError(e)) {
                    log.warn("PTL detected via exception, will reduce batch (attempt {}/{})",
                            ptlAttempt + 1, MAX_PTL_RETRIES, e);
                    // 转入统一 PTL 缩小重试路径
                    summary = "prompt is too long";
                } else if (e instanceof InterruptedException) {
                    throw (InterruptedException) e;
                } else if (e.getCause() instanceof InterruptedException) {
                    throw (InterruptedException) e.getCause();
                } else if (e instanceof Error) {
                    throw (Error) e;
                } else if (e instanceof RuntimeException) {
                    throw (RuntimeException) e;
                } else {
                    throw new IllegalStateException(e);
                }
            }

            // PTL 检测：若返回 PTL 错误（内容文本或异常转译），缩小范围重试
            if (isPromptTooLong(summary)) {
                int currentSize = currentBatch.size();
                List<ChatMessage> reduced = reduceBatchPreservingSummaries(currentBatch);
                if (reduced == null || reduced.size() >= currentSize) {
                    log.warn("PTL retry exhausted (attempt {}/{}), batch has no safe boundary",
                            ptlAttempt + 1, MAX_PTL_RETRIES);
                    return null;
                }

                currentBatch = reduced;

                log.warn("PTL detected, reduced batch from {} to {} messages (attempt {}/{})",
                        currentSize, reduced.size(), ptlAttempt + 1, MAX_PTL_RETRIES);
                continue;
            }

            return summary;
        }

        return null;
    }
}