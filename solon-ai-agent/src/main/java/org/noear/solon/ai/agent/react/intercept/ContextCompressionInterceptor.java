/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.agent.react.intercept;

import com.knuddels.jtokkit.api.Encoding;
import org.noear.solon.Utils;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.i18n.AgentI18n;
import org.noear.solon.ai.agent.i18n.AgentI18nKeys;
import org.noear.solon.ai.agent.react.PlanContextRenderer;
import org.noear.solon.ai.agent.react.AbsReActInterceptor;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.ReActStyle;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.intercept.compress.CompressionUtil;
import org.noear.solon.ai.agent.trace.Metrics;
import org.noear.solon.ai.chat.CacheControl;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.content.AbsMedia;
import org.noear.solon.ai.chat.content.ContentBlock;
import org.noear.solon.ai.chat.content.Contents;
import org.noear.solon.ai.chat.content.ImageBlock;
import org.noear.solon.ai.chat.message.*;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.ToolCall;
import org.noear.solon.ai.chat.tool.ToolCallJsonSanitizer;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.core.util.Assert;
import org.noear.solon.lang.Preview;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 语义保护型上下文压缩拦截器
 *
 * <p>在 Agent 推理开始前（{@code onReasonStart}），当消息数量或 Token 数超过阈值时，
 * 自动对工作记忆区进行无损（或近无损）压缩。核心目标：
 * <ul>
 *   <li><b>初心链保护</b>：标记为 {@code META_FIRST} 的消息（如 system prompt、用户原始问题）永不压缩</li>
 *   <li><b>Tool-use 原子对保护</b>：{@code Assistant(with tool_calls)} ↔ {@code ToolMessage} 的调用-结果配对不会被拆散</li>
 *   <li><b>多轮追溯保留</b>：当最后一条是 ToolMessage 时，向前追溯至完整的源头 Assistant(with tool_calls)，
 *       确保工具调用链的完整性</li>
 *   <li><b>Token 预算控制</b>：通过 {@link #estimateTokens} 精确计算消息 Token 开销，
 *       预留摘要空间后按双维度（数量+Token）确定保留窗口</li>
 * </ul>
 *
 * @author noear
 * @since 3.9.4
 * @since 4.0.0
 */
@Preview("3.8.2")
public class ContextCompressionInterceptor extends AbsReActInterceptor {
    private static final Logger log = LoggerFactory.getLogger(ContextCompressionInterceptor.class);

    public final static String META_COMPRESSED = "_compressed";
    public final static double MAX_CONTEXT_LENGTH_RATIO_DEFAULT = 0.8D;
    public final static double TOKEN_TARGET_RATIO_DEFAULT = 0.3D;

    // 复用 CompressionUtil 的 Encoding 实例，避免重复加载编码注册表（~2MB 内存开销）
    private static final Encoding ENCODING_FOR_MODEL = CompressionUtil.getEncoding();
    private static final String META_TOKEN_SIZE = "token_size";
    // 请求在 ChatRequestDesc.prepare() 阶段仍可能被默认指令、Talent 和 ChatInterceptor 扩展。
    // 这里保留有限安全余量，不提前执行这些有副作用的扩展逻辑。
    private static final double REQUEST_PREPARATION_RESERVE_RATIO = 0.05D;
    private static final int MIN_REQUEST_PREPARATION_RESERVE = 256;
    private static final int MAX_REQUEST_PREPARATION_RESERVE = 2_000;
    // 摘要预算过小时不生成只有标点/截断标记的无意义摘要。
    private static final int MIN_SUMMARY_TOKENS = 32;
    // 摘要预留下限（与 HierarchicalCompressionStrategy 默认上限一致）。
    // 实测交接记录（cl100k 口径）中位约 1800、p90 约 2300 Token：上限 2000 时约 1/3 被截断，2500 时约 5%（gitee IKZUUD）
    private static final int MIN_SUMMARY_RESERVE = 2_500;
    // 收敛时截短最新一组工具结果，每条至少保留的 Token 数
    private static final int MIN_SHRINK_TOKENS = 128;
    // 单条消息自动上限的封顶（Token）：大窗口模型下按窗口推导会大到形同虚设（1M 窗口约 37.5 万），
    // 一条巨型工具结果会被之后每轮重传（gitee IL057J）。显式 setPerMessageCap 不受此限
    static final int MAX_AUTO_PER_MESSAGE_CAP = 32_000;

    // ⭐ minReservedMessages 动态推导参数（仅当未显式设置时生效）。
    //    保护段目标占 windowBudget 的比例：从保留窗口尾部向前累加，能装进该预算的最近条数即为动态下限。
    private static final double MIN_RESERVED_BUDGET_RATIO = 0.25D;
    //    动态保留条数绝对下限（保住最近一轮 user/assistant/tool 交互的连贯性）。
    private static final int MIN_RESERVED_FLOOR = 3;
    //    动态保留条数绝对上限（防止大上下文模型下保护段无节制膨胀）。
    private static final int MIN_RESERVED_CEIL = 20;

    // 模型上下文窗口默认值（当 ChatModel 未提供 contextLength 时使用）
    private long defaultContextLength = 128_000L;

    /** 设置上下文窗口默认值。 */
    public void setDefaultContextLength(long defaultContextLength) {
        if (defaultContextLength <= 0) {
            throw new IllegalArgumentException("defaultContextLength must be positive: " + defaultContextLength);
        }
        this.defaultContextLength = defaultContextLength;
    }

    // 注：只按 Token 估算比例触发压缩，不按消息条数（条数与花费、窗口压力都不对应，
    //    大窗口模型下会早早触发、反复改写摘要，gitee IL057J）。构造器与 setter 里的 maxMessages 只为接口兼容保留，不再生效。
    // ⭐ Token 维度的压缩目标比例（滞后带）。
    //    非强制压缩时，压缩后总量（固定开销 + 摘要 + 保留原文）的目标 = 触发阈值 × tokenTargetRatio，
    //    为后续轮次留出增长空间；否则压缩后贴着阈值，下一两轮就会再次触发，摘要被反复改写（gitee IKZUUD）。
    //    默认 0.3（约为窗口的 22%）：
    //    压缩后少留原文、长时间不再压缩，摘要改写少、缓存更稳（gitee IL057J）。收敛阶段仍按完整预算兜底。
    private double tokenTargetRatio = TOKEN_TARGET_RATIO_DEFAULT;
    // maxContextLengthRatio: 模型上下文窗口比例（默认 0.8，即 MAX_CONTEXT_LENGTH_RATIO_DEFAULT），用于计算最终 Token 阈值：contextLength × maxContextLengthRatio
    private double maxContextLengthRatio = MAX_CONTEXT_LENGTH_RATIO_DEFAULT;
    // 重试次数（默认 3）
    private int maxRetries = 3;

    // 保留窗口的最小消息数下限。
    // ⭐ 语义：0（哨兵，默认）表示未显式设置 → 按 windowBudget 动态推导（见 resolveMinReserved），
    //    随模型上下文长度自适应；> 0 表示用户显式覆盖，直接采用该值（下限 3）。
    // 作用：防止 Token 维度截断导致保留窗口被压缩到只剩 1~2 条消息。
    private int minReservedMessages;
    // 单条消息硬上限（0 表示由系统自动推导，见 enforcePerMessageCap，自动值不超过 MAX_AUTO_PER_MESSAGE_CAP）
    //    按 Token 数截断（不按字符数），更精确。
    private int perMessageCap = 0;

    // 压缩策略
    private final CompressionStrategy compressionStrategy;

    /**
     * 设置消息数量阈值。
     *
     * @deprecated 4.3.0 只按 Token 估算比例触发压缩，本设置不再生效（仅为接口兼容保留）
     */
    @Deprecated
    public void setMaxMessages(int maxMessages) {
    }

    /**
     * 设置消息数量维度的触发滞后系数。
     *
     * @deprecated 4.3.0 只按 Token 估算比例触发压缩，本设置不再生效（仅为接口兼容保留）
     */
    @Deprecated
    public void setMessageTriggerFactor(double messageTriggerFactor) {
    }

    /**
     * 设置 Token 维度的压缩目标比例（(0, 1]，默认 {@value #TOKEN_TARGET_RATIO_DEFAULT}）。
     * <p>非强制压缩时，压缩后总量的目标为触发阈值 × ratio，为后续轮次留出增长空间。
     * 值越小，压缩后保留的近期原文越少、下次压缩来得越晚；设为 1.0 表示无滞后。
     * 强制压缩（服务端报上下文超限）不受影响，按失败次数逐级收紧。
     *
     * @since 4.3.0
     */
    public void setTokenTargetRatio(double tokenTargetRatio) {
        if (Double.isNaN(tokenTargetRatio) || Double.isInfinite(tokenTargetRatio)
                || tokenTargetRatio <= 0D || tokenTargetRatio > 1D) {
            throw new IllegalArgumentException("tokenTargetRatio must be greater than 0 and less than or equal to 1");
        }
        this.tokenTargetRatio = tokenTargetRatio;
    }

    /** 设置上下文窗口使用比例（(0, 1]）。 */
    public void setMaxContextLengthRatio(double maxContextLengthRatio) {
        if (Double.isNaN(maxContextLengthRatio) || Double.isInfinite(maxContextLengthRatio)
                || maxContextLengthRatio <= 0D || maxContextLengthRatio > 1D) {
            throw new IllegalArgumentException("maxContextLengthRatio must be greater than 0 and less than or equal to 1");
        }

        this.maxContextLengthRatio = maxContextLengthRatio;
    }
    
    /** 设置压缩策略重试次数。 */
    public void setMaxRetries(int maxRetries) {
        this.maxRetries = maxRetries;
    }

    /**
     * 设置保留窗口最小消息数（显式覆盖）。
     * <p>传入正数视为显式覆盖，存为 {@code max(3, v)}；传入 {@code <= 0} 表示恢复动态推导
     * （按 windowBudget 随模型上下文长度自适应，见 {@link #resolveMinReserved}）。
     */
    public void setMinReservedMessages(int minReservedMessages) {
        this.minReservedMessages = (minReservedMessages <= 0) ? 0 : Math.max(3, minReservedMessages);
    }

    /**
     * 设置单条消息 Token 硬上限（MicroCompact 守卫）。
     * <p>当一条消息的 Token 数超过此值时，其内容将被头尾截断。
     * 设置为 0 表示由系统按 Token 阈值自动推导（不超过 {@value #MAX_AUTO_PER_MESSAGE_CAP}）。
     *
     * @param perMessageCap Token 上限，0 表示自动推导
     */
    public void setPerMessageCap(int perMessageCap) {
        this.perMessageCap = Math.max(0, perMessageCap);
    }

    /**
     * 构造器。
     *
     * @param maxMessages 不再生效（只按 Token 触发），仅为接口兼容保留
     * @deprecated 4.3.0
     */
    @Deprecated
    public ContextCompressionInterceptor(int maxMessages, CompressionStrategy compressionStrategy) {
       this(maxMessages,MAX_CONTEXT_LENGTH_RATIO_DEFAULT, compressionStrategy);
    }

    /**
     * 构造器。
     *
     * @param maxMessages 不再生效（只按 Token 触发），仅为接口兼容保留
     * @deprecated 4.3.0
     */
    @Deprecated
    public ContextCompressionInterceptor(int maxMessages, double maxContextRatio, CompressionStrategy compressionStrategy) {
        setMaxContextLengthRatio(maxContextRatio);
        // minReservedMessages 保持哨兵 0 → 默认走动态推导（见 resolveMinReserved）；显式 setter 可覆盖。
        this.compressionStrategy = compressionStrategy;
    }

    /**
     * 构造器。
     *
     * @param maxMessages 不再生效（只按 Token 触发），仅为接口兼容保留
     * @deprecated 4.3.0
     */
    @Deprecated
    public ContextCompressionInterceptor(int maxMessages, double maxContextRatio,int maxRetries, CompressionStrategy compressionStrategy) {
        setMaxContextLengthRatio(maxContextRatio);
        // minReservedMessages 保持哨兵 0 → 默认走动态推导（见 resolveMinReserved）；显式 setter 可覆盖。
        this.maxRetries = maxRetries;
        this.compressionStrategy = compressionStrategy;
    }

    /**
     * 构造器。
     * @since 4.3.0
     */
    public ContextCompressionInterceptor(CompressionStrategy compressionStrategy) {
        this.compressionStrategy = compressionStrategy;
    }

    /** 无参构造器。 */
    public ContextCompressionInterceptor() {
       this(null);
    }

    /**
     * 复制实例
     *
     * @param maxMessages 不再生效（只按 Token 触发），仅为接口兼容保留
     * @deprecated 4.3.0
     */
    @Deprecated
    public ContextCompressionInterceptor copyWith(int maxMessages) {
        return copyWith();
    }

    public ContextCompressionInterceptor copyWith() {
        ContextCompressionInterceptor tmp = new ContextCompressionInterceptor(this.compressionStrategy);
        tmp.maxContextLengthRatio = this.maxContextLengthRatio;
        tmp.maxRetries = this.maxRetries;
        tmp.minReservedMessages = this.minReservedMessages;
        tmp.perMessageCap = this.perMessageCap;
        tmp.defaultContextLength = this.defaultContextLength;
        tmp.tokenTargetRatio = this.tokenTargetRatio;

        return tmp;
    }

    private long finalContextLength(ChatModel model){
        long contextLength = this.defaultContextLength;
        try {
            if (model != null && model.getConfig() != null) {
                long modelContext = model.getConfig().getContextLength();
                if (modelContext > 0) {
                    contextLength = modelContext;
                }
            }
        } catch (Exception e) {
            if (log.isDebugEnabled()) {
                log.debug("Failed to resolve model context length, using default context window={}", this.defaultContextLength, e);
            }
        }

        return contextLength;
    }

    /**
     * 压缩的 Token 阈值，为上下文压缩提供依据。
     *
     * <p>优先使用模型配置的 {@code contextLength} 与 {@link #maxContextLengthRatio}
     * 的乘积；当模型未提供 contextLength 时，回退到 {@link #defaultContextLength}。
     * 会话历史策略按它计算历史预算，与压缩同口径。</p>
     *
     * @since 4.2.0
     */
    public int getTokenThreshold(ChatModel model) {
        long contextLength = finalContextLength(model);

        double threshold = Math.floor(contextLength * maxContextLengthRatio);
        return (int) Math.max(1D, Math.min(Integer.MAX_VALUE, threshold));
    }

    /**
     * 动态推导压缩后至少保留的近期消息条数。
     *
     * <p>该方法在每次压缩执行时现算（消息大小每次不同，不可缓存）：
     * <ul>
     *   <li>显式设置（{@code minReservedMessages > 0}）时直接返回用户值；</li>
     *   <li>否则从尾部向前累加 Token，取能装进 {@code windowBudget × RATIO} 的最近条数，
     *       clamp 到 {@code [FLOOR, CEIL]}。</li>
     * </ul>
     * 该值随模型上下文长度自适应，且保护段永远不会显著超出 Token 预算，
     * 从而避免单条巨型消息撑爆保护段导致的连续压缩抖动。</p>
     *
     * @param messages      当前（已经 MicroCompact 后的）完整消息列表
     * @param firstListSize 固定前缀（初心链）大小，不纳入保留窗口统计
     * @param windowBudget  本次压缩的保留窗口 Token 预算
     */
    private int resolveMinReserved(List<ChatMessage> messages, int firstListSize, int windowBudget) {
        if (this.minReservedMessages > 0) {
            return this.minReservedMessages; // 显式覆盖优先
        }
        int reservedBudget = (int) (windowBudget * MIN_RESERVED_BUDGET_RATIO);
        int count = 0;
        int running = 0;
        for (int i = messages.size() - 1; i >= firstListSize; i--) {
            running += estimateMessageTokens(messages.get(i)) + 4; // +4 与 estimateTokens 每条 overhead 同口径
            if (count > 0 && running > reservedBudget) {
                break; // 至少纳入 1 条后才允许因超预算中断
            }
            count++;
        }
        return Math.min(MIN_RESERVED_CEIL, Math.max(MIN_RESERVED_FLOOR, count));
    }

    @Override
    /** 推理开始前执行上下文压缩。 */
    public void onReasonStart(ReActTrace trace, StringBuilder systemPromptBuf) {
        compressContext(trace,
                systemPromptBuf == null ? null : systemPromptBuf.toString(),
                false,
                0);
    }

    @Override
    /** 重试时因上下文超限触发强制压缩。 */
    public boolean onReasonRetry(ReActTrace trace, Throwable error, int attempt, String systemPrompt) {
        if (!CompressionUtil.isPromptTooLongError(error)) {
            return false;
        }
        return compressContext(trace, systemPrompt, true, attempt);
    }

    /**
     * 执行上下文压缩。强制模式用于服务端返回上下文超限后收紧工作记忆。
     *
     * @param force      是否为强制收紧模式（PTL 触发）
     * @param forceLevel 强制收紧级别。语义与 {@link ReActInterceptor#onReasonRetry} 的
     *                   {@code attempt} 一致，采用 <b>1-based</b>（首次 PTL 收紧为 1）。
     *                   非强制路径（onReasonStart）传 0 即可，方法内部会统一归一化，
     *                   不依赖调用方保证具体基准值。
     */
    private boolean compressContext(ReActTrace trace, String systemPrompt,
                                    boolean force, int forceLevel) {
        ReActOptions options = trace.getOptions();
        if (options == null || trace.getWorkingMemory() == null) {
            return false;
        }

        // 本次压缩的摘要请求用量累加器：只由 CompressionUtil.addCompressionUsage 写入，
        // 与轨迹主指标分开记账。用显式累加器而不是“指标前后差值”，才能保证事件里的
        // summaryUsage 就是摘要请求本身，不会把压缩期间其它模型调用（如向量归档的 embedding）算进来。
        // 经 trace extras 交给策略侧（与 SUMMARY_BUDGET_KEY 同一机制，不改策略接口）。
        Metrics summaryUsage = new Metrics();
        trace.setExtra(CompressionUtil.SUMMARY_USAGE_KEY, summaryUsage);
        try {
            return doCompressContext(trace, options, systemPrompt, force, forceLevel, summaryUsage);
        } finally {
            Map<String, Object> extras = trace.getExtras();
            if (extras != null) {
                extras.remove(CompressionUtil.SUMMARY_USAGE_KEY);
            }
        }
    }

    /**
     * 压缩主体。
     *
     * @param summaryUsage 本次压缩的摘要请求用量累加器（只读汇总给事件；策略侧经 trace extras 写入）
     */
    private boolean doCompressContext(ReActTrace trace, ReActOptions options, String systemPrompt,
                                      boolean force, int forceLevel, Metrics summaryUsage) {
        ChatModel chatModel = options.getChatModel();
        List<ChatMessage> originalMessages = trace.getWorkingMemory().getMessages();

        // ⭐ 最终 Token 阈值，同时用于单消息守卫、触发判断和压缩目标预算。
        int compressionTokenThreshold = getTokenThreshold(chatModel);
        List<ChatMessage> messages = enforcePerMessageCap(trace, originalMessages, compressionTokenThreshold);
        boolean microCompacted = messages != originalMessages;

        // ⭐ 标记静态上下文边界（为 Dialect 层的 cache_control 提供依据）
        //    当配置了 CacheControl 时，确保系统提示词和工具定义作为一个完整的
        //    可缓存块被保留，不被压缩逻辑破坏其结构性完整性。
        markStaticContextBoundary(trace, systemPrompt);

        // 收集 tools 元信息（仅 NATIVE_TOOL 模式下 LLM 会接收 tools 定义）。
        // 合并顺序必须与 ChatRequestDescDefault + ReasonTask 一致：模型默认工具先进入，
        // Agent 工具及协议工具随后按名称覆盖，避免漏算默认工具或重复计算同名工具。
        int toolsTokens = 0;
        if (trace.getConfig().getStyle() == ReActStyle.NATIVE_TOOL) {
            Collection<FunctionTool> toolsDef = collectEffectiveTools(chatModel, trace);
            if (Assert.isNotEmpty(toolsDef)) {
                toolsTokens = estimateToolsTokens(toolsDef);
            }
        }

        int requestPreparationTokens = estimateRequestPreparationReserve(chatModel, compressionTokenThreshold);
        int planContextTokens = estimatePlanContextTokens(trace);
        int fixedRequestTokens = toolsTokens + requestPreparationTokens + planContextTokens;

        // 事件的 before 口径始终指进入拦截器时的原始工作记忆，不能因 MicroCompact 先发生而漂移。
        int originalMessageCount = originalMessages.size();
        int originalTokenCount = estimateTokens(originalMessages, systemPrompt) + fixedRequestTokens;

        int currentTokens = estimateTokens(messages, systemPrompt) + fixedRequestTokens;

        // 只按 Token 触发；强制模式不受本地阈值限制
        boolean tokenExceeded = currentTokens > compressionTokenThreshold;
        if (!force && !tokenExceeded) {
            pushContextChunk(trace, messages.size(), currentTokens, microCompacted,
                    originalMessageCount, messages.size(), originalTokenCount, currentTokens,
                    ContextSizeEvent.Trigger.NONE, null, summaryUsage);
            return microCompacted;
        }
        // 触发原因（压缩指标）
        ContextSizeEvent.Trigger trigger = force ? ContextSizeEvent.Trigger.FORCE : ContextSizeEvent.Trigger.TOKENS;

        // 1. 提取固定前缀。META_FIRST 理论上连续出现在工作记忆开头；若出现非连续标记，
        // 将最后一个 META_FIRST 之前的所有消息一并视为固定前缀，保持原始顺序并避免中间历史无声丢失。
        int lastFirstIdx = -1;
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).hasMetadata(AgentTrace.META_FIRST)) {
                lastFirstIdx = i;
            }
        }
        List<ChatMessage> firstList = lastFirstIdx < 0
                ? new ArrayList<>()
                : new ArrayList<>(messages.subList(0, lastFirstIdx + 1));

        Set<ChatMessage> protectedMessages = Collections.newSetFromMap(new IdentityHashMap<>());
        protectedMessages.addAll(firstList);

        // 2. 计算固定开销（systemPrompt + 固定前缀 + tools 定义 + 瞬时上下文 + 请求准备缓冲）。
        int fixedTokens = estimateTokens(firstList, systemPrompt) + fixedRequestTokens;

        // 极端场景防御：固定开销超过模型上下文比例或 maxTokens fallback 决定的预算
        int baseBudget = compressionTokenThreshold;
        if (fixedTokens >= baseBudget) {
            if (log.isWarnEnabled()) {
                log.warn("ReActAgent [{}] first chain + systemPrompt ({} tokens) exceeds budget ({}), keep first chain only",
                        trace.getAgentName(), fixedTokens, baseBudget);
            }
            boolean changed = firstList.size() < messages.size() || microCompacted;
            if (firstList.size() < messages.size()) {
                trace.getWorkingMemory().replaceMessages(new ArrayList<>(firstList));
            }
            int afterTokens = estimateTokens(firstList, systemPrompt) + fixedRequestTokens;
            pushContextChunk(trace, firstList.size(), afterTokens, changed,
                    originalMessageCount, firstList.size(), originalTokenCount, afterTokens, trigger, null,
                    summaryUsage);
            return changed;
        }

        // 3. 为压缩消息预留空间。强制模式按失败次数逐步收紧预算，
        // 避免首次 PTL 就丢失一半历史。
        int compressionBudget = baseBudget;
        double forceRatio = 1D;
        if (force) {
            double[] forceRatios = {0.8D, 0.6D, 0.4D, 0.25D};
            // forceLevel 为 1-based（与 onReasonRetry 的 attempt 对齐）：
            // 首次 PTL(=1) 取 0.8，逐次收紧至 0.25；非法值(≤0)归一化到首档，超出上限钉在末档。
            int level = Math.min(Math.max(1, forceLevel), forceRatios.length);
            forceRatio = forceRatios[level - 1];
            int minimumBudget = Math.min(1_000, baseBudget);
            compressionBudget = Math.min(baseBudget,
                    Math.max(minimumBudget, (int) (baseBudget * forceRatio)));
        }
        int availableTokens = compressionBudget - fixedTokens;
        if (availableTokens <= 0) {
            // 固定上下文无法进一步压缩时，仍删除所有可变历史，尽可能恢复请求。
            if (firstList.size() < messages.size()) {
                trace.getWorkingMemory().replaceMessages(new ArrayList<>(firstList));
                int afterTokens = estimateTokens(firstList, systemPrompt) + fixedRequestTokens;
                pushContextChunk(trace, firstList.size(), afterTokens, true,
                        originalMessageCount, firstList.size(), originalTokenCount, afterTokens, trigger, null,
                        summaryUsage);
                return true;
            }
            log.warn("ReActAgent [{}] fixed context ({} tokens) exceeds compression budget ({}), " +
                            "cannot recover context-length error", trace.getAgentName(), fixedTokens, compressionBudget);
            pushContextChunk(trace, messages.size(), currentTokens, microCompacted,
                    originalMessageCount, messages.size(), originalTokenCount, currentTokens, trigger, null,
                    summaryUsage);
            return microCompacted;
        }
        // 压缩后可变部分（摘要 + 保留窗口）的目标。
        // 非强制压缩压到触发阈值的 tokenTargetRatio（默认 0.3，只留近期一小部分原文），给后续轮次留空间：
        // 按含固定开销的总量计算 compressionBudget × tokenTargetRatio。只按可变部分打折时，固定开销大（系统提示与工具定义
        // 占阈值三四成）的小窗口压完只空出一两步的空间（gitee IKZUUD 实测）。固定开销超过预算 (1-ratio) 时，
        // 可变部分至少留可用预算的一半。强制模式已按失败次数收紧，不再叠加。收敛阶段仍用 compressionBudget 兜底。
        int variableTarget = availableTokens;
        if (!force) {
            int totalTarget = (int) (compressionBudget * tokenTargetRatio);
            variableTarget = Math.min(availableTokens, Math.max(totalTarget - fixedTokens, availableTokens / 2));
        }
        // 摘要预留：至少 MIN_SUMMARY_RESERVE（交接记录中位约 1800 Token，只给可用预算的 10% 时
        // 32k 窗口有近半数摘要被截断），但不超过可变目标的一半，给近期原文留位。
        // 没有压缩策略时不会生成新摘要，沿用原预留（只为可能保留的旧摘要留位）。
        int summaryReserve = Math.min(availableTokens, Math.max(200, (int) (availableTokens * 0.1)));
        if (compressionStrategy != null) {
            summaryReserve = Math.min(variableTarget / 2, Math.max(MIN_SUMMARY_RESERVE, summaryReserve));
        }
        int windowBudget = Math.max(0, variableTarget - summaryReserve);

        // 4. 确定截断点
        //    - targetByCount ：只在强制模式下按失败次数收紧条数；非强制时不参与，保留多少只由 Token 预算决定
        //    - targetByTokens：按 Token 预算维度的截断位置（从尾向前累加）
        //    - minReservedIdx：保留窗口的绝对下限，防止 Token 维度过度截断
        //    - summarySlots  ：压缩结果（摘要）本身也占一个消息名额，按条数切分时须先为它留位；
        //      否则收敛阶段会删掉从未交给策略的消息（既没进摘要也没保留，见 gitee IKZUUD）
        int summarySlots = compressionStrategy != null ? 1 : 0;
        // 可变消息的条数预算：只有强制模式有限，非强制不限
        int messageBudget = Integer.MAX_VALUE;
        int targetByCount = firstList.size();
        if (force) {
            int variableSize = Math.max(0, messages.size() - firstList.size());
            messageBudget = Math.max(1, (int) Math.ceil(variableSize * forceRatio));
            targetByCount = Math.max(firstList.size(), messages.size() - Math.max(0, messageBudget - summarySlots));
        }

        int targetByTokens = firstList.size();
        int runningTokens = 0;
        for (int i = messages.size() - 1; i >= firstList.size(); i--) {
            runningTokens += estimateMessageTokens(messages.get(i)) + 4;
            if (runningTokens > windowBudget) {
                // 当前消息是首条导致超预算的消息，应进入过期区参与摘要。
                targetByTokens = i + 1;
                break;
            }
        }

        // ⭐ 保留窗口绝对下限保护
        //    无论 Token 预算多紧张，保留窗口至少保留 minReserved 条消息。
        //    minReserved 优先取用户显式值，否则按 windowBudget 动态推导（随模型上下文长度自适应）。
        //    这样可以避免单条大消息（如文件读取结果）占满预算后，
        //    Agent 的历史上下文被压缩到只剩 1~2 条消息，导致之前的工作白费。
        int minReserved = resolveMinReserved(messages, firstList.size(), windowBudget);
        int minReservedIdx = Math.max(firstList.size(),
                messages.size() - (force ? 0 : minReserved));

        int rawTargetByTokens = targetByTokens;  // 保存原始Token截断位置，供步骤6.1使用
        boolean nativeToolMode = trace.getConfig().getStyle() == ReActStyle.NATIVE_TOOL;
        int targetIdx = Math.max(targetByCount, Math.min(targetByTokens, minReservedIdx));
        targetIdx = alignStartToToolCallGroup(messages, targetIdx, firstList.size(), nativeToolMode);

        // 5. ⭐ 原子对对齐（防止 tool-use 原子对被截断为两段）
        //    若 targetIdx 落在 ToolMessage 或 Observation 上，向前回退至配套的 Assistant(with tool_calls)；
        //    若落在 Assistant(with tool_calls) 上，保留（这是原子对的正确起点）；
        //    若落在普通消息上（User / Assistant thought），保留（不存在配对问题）。
        //    注：真正的回溯迭代由 alignStartToToolCallGroup 内部完成，此处仅需判定一次，故用 if 而非循环。
        if (targetIdx > firstList.size() && targetIdx < messages.size()) {
            ChatMessage msg = messages.get(targetIdx);
            if (isToolOutputForMode(msg, nativeToolMode)) {
                int aligned = alignStartToToolCallGroup(messages, targetIdx, firstList.size(), nativeToolMode);
                if (aligned < targetIdx) {
                    targetIdx = aligned;
                }
            }
        }

        // 6. 语义连贯补齐：若截断点前一条为带思考内容的 Assistant thought，一并纳入保留区
        //    使 LLM 获得完整的推理上下文（排除空壳消息：既无 content 也无 tool_calls 的不应纳入）
        //    强制 PTL 收敛时不额外扩张窗口，避免语义补齐抵消按失败级别计算出的缩减比例。
        //    补齐只是尽力而为：收敛阶段仍从最旧删起，预算不够时 thought 先走。
        //    不能豁免它：thought 是保留区最旧的一条，豁免后删的必然是紧跟其后的消息，留下「thought + 断档」。
        if (!force && targetIdx > firstList.size()) {
            ChatMessage prev = messages.get(targetIdx - 1);
            if (prev instanceof AssistantMessage
                    && Assert.isEmpty(((AssistantMessage) prev).getToolCalls())
                    && Assert.isNotEmpty(((AssistantMessage) prev).getText())) {
                targetIdx--;
            }
        }

        // 6.1 Token 预算补偿校验 + 保护段摘要标记
        //    语义补齐（步骤 5-6）或 minReserved 保护可能导致保留窗口超出 Token 预算。
        //    需要区分两种场景：
        //    - 保护起效了（rawTargetByTokens > minReservedIdx）
        //      对保护段 [targetIdx..rawTargetByTokens) 做摘要压缩，不调整 targetIdx
        //    - 保护没起效
        //      回归 Token 预算截断位置，跳过 ToolMessage 头部
        boolean protectedSummaryApplied = false;
        int actualWindowTokens = 0;
        for (int i = targetIdx; i < messages.size(); i++) {
            actualWindowTokens += estimateMessageTokens(messages.get(i)) + 4;
        }
        if (actualWindowTokens > windowBudget) {
            if (rawTargetByTokens > minReservedIdx) {
                // 保护起效但预算超了 → 标记后续对保护段做摘要压缩，不调整 targetIdx
                protectedSummaryApplied = true;
                rawTargetByTokens = alignStartToToolCallGroup(messages, rawTargetByTokens, targetIdx, nativeToolMode);
            } else {
                // 保护没起效 → 回退到预算截断点，并按 tool-use 原子组向前补齐
                targetIdx = alignStartToToolCallGroup(messages, Math.max(firstList.size(), targetByTokens), firstList.size(), nativeToolMode);
            }
        }

        // 6.2 条数兜底：原子组对齐可能把起点前移，使保留窗口（含摘要名额）超出消息预算。
        //     此时按原子组把起点向后推，让多出的消息进入过期区交给策略总结，而不是在收敛阶段被直接删除。
        if (!protectedSummaryApplied) {
            targetIdx = fitWindowToMessageBudget(messages, targetIdx, firstList.size(),
                    messageBudget, summarySlots, nativeToolMode);
        }

        boolean anySummaryAdded = false;
        // 本次新生成的摘要（压缩指标用）
        List<ChatMessage> newSummaries = new ArrayList<>();

        // 7. 重构 WorkingMemory
        //    过期区与保护段（minReserved 保护起效且超预算时的 [targetIdx..rawTargetByTokens)）合并为一次摘要调用：
        //    只产生一份摘要、独占摘要预算。原来两段各调一次模型、各分一半预算，摘要容易被截断。
        int summarizeEnd = protectedSummaryApplied ? rawTargetByTokens : targetIdx;

        // 7.0 最新一组（最后一条消息所在的原子组）始终原样保留，不交给策略：模型刚执行的动作及其结果是继续执行最需要的上下文。
        //     它单独就超过窗口预算时（如一轮并行读多个大文件），由收敛阶段截短其中的工具结果（最新一轮只缩短不省略）。
        //     条数预算放不下这一组时不做保护，仍按条数切分。
        int newestGroupStart = alignStartToToolCallGroup(messages, messages.size() - 1, firstList.size(), nativeToolMode);
        if (newestGroupStart > firstList.size() && summarizeEnd > newestGroupStart
                && (messages.size() - newestGroupStart) + summarySlots <= messageBudget) {
            summarizeEnd = newestGroupStart;
        }
        List<ChatMessage> compressed = new ArrayList<>();
        compressed.addAll(firstList);

        if (summarizeEnd > firstList.size() && summarizeEnd <= messages.size()) {
            List<ChatMessage> expired = new ArrayList<>(messages.subList(firstList.size(), summarizeEnd));
            // 旧摘要不能无声丢失：与新增过期历史一起交给策略，形成滚动摘要。
            // 策略可以据此合并上一代摘要和本轮新增内容，避免摘要链被截断。
            List<ChatMessage> historyToCompress = new ArrayList<>(expired);
            List<ChatMessage> pureHistory = expired.stream()
                    .filter(m -> !m.hasMetadata(META_COMPRESSED))
                    .collect(Collectors.toList());

            if (!historyToCompress.isEmpty()) {
                boolean summaryAdded = false;
                if (compressionStrategy != null) {
                    CompressionContext compressionContext = new CompressionContext(systemPrompt, messages,
                            currentTokens, finalContextLength(chatModel), force);
                    ChatMessage summaryMsg = safeCompress(chatModel, trace, historyToCompress, summaryReserve,
                            compressionContext);
                    if (summaryMsg != null) {
                        compressed.add(summaryMsg);
                        newSummaries.add(summaryMsg);
                        summaryAdded = true;
                        anySummaryAdded = true;
                    }
                }
                if (!summaryAdded) {
                    // 策略失败时至少保留最近的旧摘要；它已经是压缩后的有效状态，不能被静默丢弃。
                    for (ChatMessage oldSummary : expired) {
                        if (oldSummary.hasMetadata(META_COMPRESSED)) {
                            compressed.add(oldSummary);
                        }
                    }
                    if (!pureHistory.isEmpty()) {
                        // ⭐ fallback 原子序列追溯（零成本裁剪路径，不调用 LLM 生成摘要）
                        //    当无压缩策略、或策略返回 null（LLM 调用失败/返回无效摘要）时走此分支。
                        //
                        // 问题背景：过期区（expired）可能包含不完整的 tool-use 原子对。
                    // 例如 [Assistant(tc=[search]), Tool(res)] 被整体移入过期区，
                    // 若直接丢弃、仅保留保留窗口内的后续轮次，恢复后的上下文会变成：
                    //   [Tool(res)] → [下一个 Assistant(tc=...)]
                    // 此时 Tool(res) 找不到配对的 tool_calls → LLM 感知异常。
                    //
                    // 追溯策略：从过期区末尾向前查找，找到最后一个完整的 tool-use 序列。
                    // 一条 Assistant(with tool_calls) 可能触发多个 ToolMessage，
                    // 甚至多轮交错调用如 [Assistant(tc=A), Tool(A1), Assistant(tc=B), Tool(B)]。
                    // 需要保留从最后一个源头 Assistant(with tc) 到末尾的全部消息。
                    int captureStart = findFallbackStart(pureHistory, nativeToolMode);
                    if (protectedSummaryApplied && targetIdx < summarizeEnd) {
                        // 保护段本应由 minReserved 保留，只是为了省 Token 才交给策略；没有摘要时整段保留，交由收敛阶段处理预算
                        int protectedStart = indexOfIdentity(pureHistory, messages.get(targetIdx));
                        if (protectedStart >= 0) {
                            captureStart = Math.min(captureStart, protectedStart);
                        }
                    }
                    for (int i = captureStart; i < pureHistory.size(); i++) {
                        compressed.add(pureHistory.get(i));
                    }
                    }
                }
            }
        }

        // 保留窗口尾部
        compressed.addAll(messages.subList(summarizeEnd, messages.size()));

        // 8. 更新工作区
        int beforeSize = messages.size();
        compressed = removeDanglingToolOutputs(compressed, nativeToolMode);
        int ordinaryBeforeConverge = countOrdinaryMessages(compressed, protectedMessages);
        compressed = convergeToBudget(compressed, systemPrompt,
                fixedRequestTokens, compressionBudget,
                messageBudget, nativeToolMode, protectedMessages,
                CompressionUtil.localeOf(trace));
        if (anySummaryAdded && log.isWarnEnabled()) {
            // 摘要已成功生成，收敛阶段却仍删除了未交给策略的普通消息：这些内容既不在摘要里也不在上下文里
            int dropped = ordinaryBeforeConverge - countOrdinaryMessages(compressed, protectedMessages);
            if (dropped > 0) {
                log.warn("ReActAgent [{}] {} unsummarized message(s) dropped while converging to budget " +
                                "(tokens: {}, messages: {})",
                        trace.getAgentName(), dropped, compressionBudget, messageBudget);
            }
        }
        int afterTokens = estimateTokens(compressed, systemPrompt) + fixedRequestTokens;
        boolean changed = microCompacted || !compressed.equals(messages);
        if (changed) {
            trace.getWorkingMemory().replaceMessages(compressed);

            if (log.isDebugEnabled()) {
                log.debug("ReActAgent [{}] compressed: {} -> {} messages (FirstChain size: {})",
                        trace.getAgentName(), beforeSize, compressed.size(), firstList.size());
            }

            // ⭐ 压缩效果警告
            //    如果压缩后消息数 >= 原始 90%，说明压缩效果不显著。
            //    常见原因：保留窗口已占满，或被 minReserved 保护覆盖。
            if (compressed.size() >= beforeSize * 0.9) {
                if (log.isWarnEnabled()) {
                    log.warn("ReActAgent [{}] compression ineffective: {} -> {} messages ({}% reduction). " +
                                    "Consider adjusting minReservedMessages.",
                            trace.getAgentName(), beforeSize, compressed.size(),
                            (beforeSize > 0) ? (beforeSize - compressed.size()) * 100 / beforeSize : 0);
                }
            }

            pushContextChunk(trace, compressed.size(), afterTokens, true,
                            originalMessageCount, compressed.size(),
                            originalTokenCount, afterTokens, trigger, retained(newSummaries, compressed),
                            summaryUsage);
        } else {
            // 压缩条件触发但实际未变更（兜底），仍推送当前状态（前后值一致，表示未发生改变）
            pushContextChunk(trace, messages.size(), currentTokens, false,
                    originalMessageCount, messages.size(), originalTokenCount, currentTokens, trigger, null,
                    summaryUsage);
        }
        return changed;
    }

    /**
     * 安全执行压缩策略并校验摘要 Token 预算。
     * <p>调用压缩策略生成摘要，统一写入 {@code META_COMPRESSED} 标记，
     * 并在摘要 Token 超预算时做头尾截断重建。策略失败或结果无效时返回 null。</p>
     *
     * <p>注意：将摘要硬收敛到目标预算的逻辑由 {@link #convergeToBudget} 负责，
     * 该方法优先删除普通可变历史，再删除旧摘要，最新摘要最后处理；
     * Assistant(tool_calls) 与其连续工具结果始终整组删除，避免产生错位消息；
     * META_FIRST 属于固定上下文，不参与删除；若固定上下文本身超限则保留并告警。</p>
     */
    /** 兼容内部测试及旧反射调用（无请求上下文） */
    private ChatMessage safeCompress(ChatModel chatModel, ReActTrace trace, List<ChatMessage> messages,
                                     int summaryTokenBudget) {
        return safeCompress(chatModel, trace, messages, summaryTokenBudget, null);
    }

    private ChatMessage safeCompress(ChatModel chatModel, ReActTrace trace, List<ChatMessage> messages,
                                     int summaryTokenBudget, CompressionContext compressionContext) {
        if (summaryTokenBudget < MIN_SUMMARY_TOKENS) {
            return null;
        }
        try {
            // 把本段摘要预算告诉策略（不改接口：经 trace extras 传递，调用结束即清除），
            // 策略可据此在自身限长时就收紧，避免存下的滚动摘要比上下文里的更长。
            Map<String, Object> extras = trace.getExtras();
            ChatMessage strategyResult;
            if (extras != null) {
                extras.put(CompressionUtil.SUMMARY_BUDGET_KEY, Math.max(1, Math.min(summaryTokenBudget,
                        this.perMessageCap > 0 ? this.perMessageCap : summaryTokenBudget)));
            }
            try {
                strategyResult = compressionStrategy.compress(chatModel, Math.max(1, maxRetries), trace,
                        messages, compressionContext);
            } finally {
                if (extras != null) {
                    extras.remove(CompressionUtil.SUMMARY_BUDGET_KEY);
                }
            }
            if (strategyResult == null) {
                return null;
            }

            // 策略结果可能直接引用输入历史或外部共享对象；所有规范化和截断只作用于安全语义副本。
            ChatMessage summary = detachedCompressionResult(strategyResult);
            if (summary == null) {
                log.warn("ReActAgent [{}] compression result cannot be safely detached, fallback to safe trimming",
                        trace.getAgentName());
                return null;
            }

            // 策略接口不要求实现方添加标记；由编排器统一写入规范值。
            summary.addMetadata(META_COMPRESSED, 1);

            // ⭐ 统一 Token 口径：摧要预算校验一律用拦截器口径 estimateMessageTokens（与 windowBudget/
            // summaryReserve 同源）。策略内部可能另用 CompressionUtil.countTokens 做自保限长（如 maxSummaryLength），
            // 两者对纯文本 UserMessage 数值一致（estimateMessageTokens 对 UserMessage 仅计 content+media，
            // 无额外结构开销）；即使不一致，本处的拦截器口径也是最终权威判定，避免口径漂移。
            int effectiveSummaryBudget = Math.max(1, Math.min(summaryTokenBudget,
                    this.perMessageCap > 0 ? this.perMessageCap : summaryTokenBudget));
            if (estimateMessageTokens(summary) <= effectiveSummaryBudget) {
                return summary;
            }

            String content = summary.getContent();
            if (content == null || content.isEmpty()) {
                log.warn("ReActAgent [{}] oversized compression result has no trimmable text, fallback to safe trimming",
                        trace.getAgentName());
                return null;
            }

            ChatMessage bounded = rebuildWithContent(summary,
                    truncateTextToTokens(content, effectiveSummaryBudget, CompressionUtil.localeOf(trace)));
            if (bounded == null) {
                // 自定义策略可能返回带厂商扩展字段或多模态块的消息；宁可回退，也不做有损重建。
                log.warn("ReActAgent [{}] oversized compression result cannot be safely rebuilt, fallback to safe trimming",
                        trace.getAgentName());
                return null;
            }
            bounded.addMetadata(META_COMPRESSED, 1);
            bounded.addMetadata(CompressionUtil.META_SUMMARY_TRUNCATED, 1);
            return bounded;
        } catch (Exception e) {
            log.warn("ReActAgent [{}] compression strategy failed, fallback to safe trimming",
                    trace.getAgentName(), e);
            return null;
        }
    }

    /**
     * 将策略返回值投影为脱离原对象的通用语义消息。
     * Assistant 的精确协议状态和 legacy raw 均不复制；旧 raw-only 工具调用先投影为 typed 语义，
     * ToolCall 也重新构造以确保 deprecated thoughtSignature 不进入压缩产物。
     */
    private ChatMessage detachedCompressionResult(ChatMessage origin) {
        ChatMessage detached;
        if (origin instanceof AssistantMessage) {
            AssistantMessage assistant = (AssistantMessage) origin;
            String thinking = assistant.getThinkingRaw();
            if (Assert.isEmpty(thinking) && assistant.hasThinking()) {
                thinking = assistant.getThinking();
            }

            List<ToolCall> toolCalls = copyToolCallsWithoutProtocolCarriers(
                    ToolCallJsonSanitizer.resolveToolCalls(assistant.getToolCalls(), assistant.getToolCallsRaw()));
            AssistantMessage copy = AssistantMessage.snapshot(
                    assistant.getText(), thinking, toolCalls,
                    Utils.isEmpty(assistant.getBlocks()) ? null : new ArrayList<>(assistant.getBlocks()),
                    Utils.isEmpty(assistant.resolveSearchResults())
                            ? null : new ArrayList<>(assistant.resolveSearchResults()),
                    Utils.isEmpty(assistant.getCitations())
                            ? null : new ArrayList<>(assistant.getCitations()),
                    null, null, assistant.getOrigin());
            detached = copy;
        } else if (origin instanceof UserMessage) {
            UserMessage user = (UserMessage) origin;
            detached = Utils.isEmpty(user.getBlocks())
                    ? ChatMessage.ofUser(origin.getContent())
                    : new UserMessage(new Contents().addBlocks(new ArrayList<>(user.getBlocks())));
        } else if (origin instanceof ToolMessage) {
            ToolMessage tool = (ToolMessage) origin;
            ToolResult result = new ToolResult();
            if (Utils.isNotEmpty(tool.getBlocks())) {
                result.addBlocks(new ArrayList<>(tool.getBlocks()));
            } else {
                result.addText(origin.getContent());
            }
            detached = new ToolMessage(result, tool.getName(), tool.getToolCallId(), tool.isReturnDirect());
        } else if (origin instanceof SystemMessage) {
            detached = ChatMessage.ofSystem(origin.getContent());
        } else {
            return null;
        }

        copyMetadataExceptTokenSize(origin, detached);
        return detached;
    }

    private List<ToolCall> copyToolCallsWithoutProtocolCarriers(List<ToolCall> source) {
        if (Utils.isEmpty(source)) {
            return null;
        }
        List<ToolCall> result = new ArrayList<>(source.size());
        for (ToolCall call : source) {
            if (call == null) {
                continue;
            }
            Map<String, Object> arguments = call.getArguments() == null
                    ? null : new LinkedHashMap<>(call.getArguments());
            result.add(new ToolCall(call.getIndex(), call.getId(), call.getName(),
                    call.getArgumentsStr(), arguments));
        }
        return result.isEmpty() ? null : result;
    }

    /** fallback 至少保留最后一条普通消息；若尾部属于工具结果，则保留完整 Action/结果组。 */
    private int findFallbackStart(List<ChatMessage> messages, boolean nativeToolMode) {
        int last = messages.size() - 1;
        if (last <= 0 || !isToolOutputForMode(messages.get(last), nativeToolMode)) {
            return Math.max(0, last);
        }

        int cursor = last;
        while (cursor > 0 && isToolOutputForMode(messages.get(cursor), nativeToolMode)) {
            cursor--;
        }
        if (messages.get(cursor) instanceof AssistantMessage) {
            AssistantMessage assistant = (AssistantMessage) messages.get(cursor);
            boolean action = nativeToolMode
                    ? Assert.isNotEmpty(assistant.getToolCalls())
                    : isTextAction(assistant);
            if (action) {
                return cursor;
            }
        }
        // 不返回孤立结果；退化为保留结果组之前最近的可独立消息。
        return Math.max(0, cursor);
    }

    private List<ChatMessage> convergeToBudget(List<ChatMessage> messages, String systemPrompt,
                                               int toolsTokens, int budget, int messageBudget,
                                               boolean nativeToolMode, Set<ChatMessage> protectedMessages,
                                               Locale locale) {
        List<ChatMessage> result = new ArrayList<>(messages);
        boolean newestShrunk = false;
        int tokens;
        while ((tokens = estimateTokens(result, systemPrompt) + toolsTokens) > budget
                || countVariableMessages(result, protectedMessages) > messageBudget) {
            int latestSummaryIdx = -1;
            for (int i = result.size() - 1; i >= 0; i--) {
                if (result.get(i).hasMetadata(META_COMPRESSED)) {
                    latestSummaryIdx = i;
                    break;
                }
            }

            // 摘要承载了已删除历史的信息，优先淘汰普通历史。
            int removableIdx = -1;
            for (int i = 0; i < result.size(); i++) {
                ChatMessage message = result.get(i);
                if (!isProtectedMessage(message, protectedMessages)
                        && !message.hasMetadata(META_COMPRESSED)) {
                    removableIdx = i;
                    break;
                }
            }

            // 普通历史已清空后，先删除旧摘要，最新摘要作为最后兜底。
            if (removableIdx < 0) {
                for (int i = 0; i < result.size(); i++) {
                    if (i != latestSummaryIdx
                            && !isProtectedMessage(result.get(i), protectedMessages)) {
                        removableIdx = i;
                        break;
                    }
                }
            }
            if (removableIdx < 0 && latestSummaryIdx >= 0
                    && !isProtectedMessage(result.get(latestSummaryIdx), protectedMessages)) {
                removableIdx = latestSummaryIdx;
            }

            if (removableIdx < 0) {
                log.warn("Fixed context exceeds compression budget ({} tokens)", budget);
                break;
            }

            int[] removeRange = findAtomicRemovalRange(result, removableIdx, nativeToolMode, protectedMessages);

            // 最新一轮只缩短、不省略（最新一轮是继续执行最需要的上下文）：
            // 要删的是最后一组普通消息、且超的只是 Token 时，先按比例截短其中的工具结果，仍超才删除。
            // 否则模型一轮并行读多个大文件时，整组结果会被删掉（既没进摘要也没留下），只能重读（gitee IKZUUD 实测）。
            if (!newestShrunk && tokens > budget
                    && countVariableMessages(result, protectedMessages) <= messageBudget
                    && isNewestOrdinaryGroup(result, removeRange[1], protectedMessages)) {
                newestShrunk = true;
                List<ChatMessage> shrunk = shrinkToolOutputs(result, removeRange[0], removeRange[1],
                        tokens - budget, nativeToolMode, locale);
                if (shrunk != null) {
                    result = shrunk;
                    continue;
                }
            }

            result.subList(removeRange[0], removeRange[1]).clear();
            result = removeDanglingToolOutputs(result, nativeToolMode);
        }
        return result;
    }

    /** 兼容内部测试及旧反射调用。使用 STRUCTURED_TEXT 模式（nativeToolMode=false）作为默认值，避免误判工具输出类型。 */
    private List<ChatMessage> convergeToBudget(List<ChatMessage> messages, String systemPrompt,
                                               int toolsTokens, int budget) {
        return convergeToBudget(messages, systemPrompt, toolsTokens, budget,
                Integer.MAX_VALUE, false, Collections.emptySet(), null);
    }

    private static int indexOfIdentity(List<ChatMessage> list, ChatMessage target) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == target) {
                return i;
            }
        }
        return -1;
    }

    /** [end, size) 之后再没有普通消息（受保护消息与压缩产物除外），即 [.., end) 是最新的一组普通消息 */
    private boolean isNewestOrdinaryGroup(List<ChatMessage> messages, int end, Set<ChatMessage> protectedMessages) {
        for (int i = end; i < messages.size(); i++) {
            ChatMessage m = messages.get(i);
            if (!isProtectedMessage(m, protectedMessages) && !m.hasMetadata(META_COMPRESSED)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 按比例截短 [start, end) 中的工具结果，使总量约减少 overTokens；每条至少保留 {@value #MIN_SHRINK_TOKENS} Token。
     * 只处理纯文本结果（多模态等无法安全重建的保持原样）。
     *
     * @return 截短后的新列表；没有可截短的结果时返回 null
     */
    private List<ChatMessage> shrinkToolOutputs(List<ChatMessage> messages, int start, int end, int overTokens,
                                                boolean nativeToolMode, Locale locale) {
        List<Integer> idx = new ArrayList<>();
        long total = 0;
        for (int i = start; i < end; i++) {
            ChatMessage m = messages.get(i);
            if (isToolOutputForMode(m, nativeToolMode)) {
                int t = estimateMessageTokens(m);
                if (t > MIN_SHRINK_TOKENS) {
                    idx.add(i);
                    total += t;
                }
            }
        }
        if (idx.isEmpty()) {
            return null;
        }
        // 截断标记与估算误差留些余量
        long allowed = Math.max((long) MIN_SHRINK_TOKENS * idx.size(), total - overTokens - 32L * idx.size());
        List<ChatMessage> result = new ArrayList<>(messages);
        boolean changed = false;
        for (int i : idx) {
            ChatMessage m = messages.get(i);
            int t = estimateMessageTokens(m);
            int cap = (int) Math.max(MIN_SHRINK_TOKENS, t * allowed / total);
            if (cap >= t || m.getContent() == null) {
                continue;
            }
            ChatMessage rebuilt = rebuildWithContent(m, truncateTextToTokens(m.getContent(), cap, locale));
            if (rebuilt != null) {
                result.set(i, rebuilt);
                changed = true;
            }
        }
        if (changed && log.isDebugEnabled()) {
            log.debug("Newest tool results shrunk to fit compression budget: {} message(s), {} -> ~{} tokens",
                    idx.size(), total, allowed);
        }
        return changed ? result : null;
    }

    /** 统计普通历史消息数（排除受保护消息与压缩产物）。 */
    private int countOrdinaryMessages(List<ChatMessage> messages, Set<ChatMessage> protectedMessages) {
        int count = 0;
        for (ChatMessage message : messages) {
            if (!isProtectedMessage(message, protectedMessages) && !message.hasMetadata(META_COMPRESSED)) {
                count++;
            }
        }
        return count;
    }

    /**
     * 按原子组向后推进保留窗口起点，直到“窗口条数 + 摘要名额”不超过消息预算。
     * 起点之前的消息进入过期区交给策略总结；只向后推，不拆开 Action 与其连续结果。
     */
    private int fitWindowToMessageBudget(List<ChatMessage> messages, int startIdx, int firstSize,
                                         int messageBudget, int summarySlots, boolean nativeToolMode) {
        int idx = startIdx;
        while (idx < messages.size()) {
            int slots = idx > firstSize ? summarySlots : 0;
            if ((messages.size() - idx) + slots <= messageBudget) {
                break;
            }
            int next = idx + 1;
            while (next < messages.size() && isToolOutputForMode(messages.get(next), nativeToolMode)) {
                next++;
            }
            idx = next;
        }
        return idx;
    }

    /** 统计可变消息数（排除受保护消息）。 */
    private int countVariableMessages(List<ChatMessage> messages, Set<ChatMessage> protectedMessages) {
        int count = 0;
        for (ChatMessage message : messages) {
            if (!isProtectedMessage(message, protectedMessages)) {
                count++;
            }
        }
        return count;
    }

    /** 判断消息是否受保护（不参与压缩删除）。 */
    private boolean isProtectedMessage(ChatMessage message, Set<ChatMessage> protectedMessages) {
        return message.hasMetadata(AgentTrace.META_FIRST) || protectedMessages.contains(message);
    }

    /** 返回原子消息组的 [start, end) 删除区间。 */
    private int[] findAtomicRemovalRange(List<ChatMessage> messages, int index,
                                         boolean nativeToolMode, Set<ChatMessage> protectedMessages) {
        int start = index;
        int end = index + 1;
        ChatMessage selected = messages.get(index);

        if (selected instanceof AssistantMessage) {
            AssistantMessage assistant = (AssistantMessage) selected;
            boolean action = nativeToolMode
                    ? Assert.isNotEmpty(assistant.getToolCalls())
                    : isTextAction(assistant);
            if (action) {
                while (end < messages.size()
                        && !isProtectedMessage(messages.get(end), protectedMessages)
                        && isToolOutputForMode(messages.get(end), nativeToolMode)) {
                    end++;
                }
            }
        } else if (isToolOutputForMode(selected, nativeToolMode)) {
            // 若命中结果消息，回溯到紧邻的源 Action，并删除完整组。
            int cursor = index - 1;
            while (cursor >= 0
                    && !isProtectedMessage(messages.get(cursor), protectedMessages)
                    && isToolOutputForMode(messages.get(cursor), nativeToolMode)) {
                cursor--;
            }
            if (cursor >= 0
                    && !isProtectedMessage(messages.get(cursor), protectedMessages)
                    && messages.get(cursor) instanceof AssistantMessage) {
                AssistantMessage assistant = (AssistantMessage) messages.get(cursor);
                boolean action = nativeToolMode
                        ? Assert.isNotEmpty(assistant.getToolCalls())
                        : isTextAction(assistant);
                if (action) {
                    start = cursor;
                    end = index + 1;
                    while (end < messages.size()
                            && !isProtectedMessage(messages.get(end), protectedMessages)
                            && isToolOutputForMode(messages.get(end), nativeToolMode)) {
                        end++;
                    }
                }
            }
        }
        return new int[]{start, end};
    }

    /** 兼容内部测试及旧反射调用。 */
    private int[] findAtomicRemovalRange(List<ChatMessage> messages, int index,
                                         boolean nativeToolMode, int protectedPrefixSize) {
        Set<ChatMessage> protectedMessages = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int i = 0; i < Math.min(protectedPrefixSize, messages.size()); i++) {
            protectedMessages.add(messages.get(i));
        }
        return findAtomicRemovalRange(messages, index, nativeToolMode, protectedMessages);
    }

    /** 判断是否为当前模式下的工具输出消息。 */
    private boolean isToolOutputForMode(ChatMessage message, boolean nativeToolMode) {
        return nativeToolMode ? message instanceof ToolMessage : isTextObservation(message);
    }

    /** 将截断起点对齐到 tool-use 原子组边界。 */
    private int alignStartToToolCallGroup(List<ChatMessage> messages, int startIdx, int minIdx,
                                           boolean nativeToolMode) {
        if (startIdx <= minIdx || startIdx >= messages.size()) {
            return startIdx;
        }

        ChatMessage msg = messages.get(startIdx);
        if (!nativeToolMode && isTextObservation(msg)) {
            for (int i = startIdx - 1; i >= minIdx; i--) {
                ChatMessage prev = messages.get(i);
                if (prev instanceof AssistantMessage && isTextAction((AssistantMessage) prev)) {
                    return i;
                }
                if (!isTextObservation(prev)) {
                    break;
                }
            }
        } else if (msg instanceof ToolMessage) {
            String toolCallId = ((ToolMessage) msg).getToolCallId();
            for (int i = startIdx - 1; i >= minIdx; i--) {
                ChatMessage prev = messages.get(i);
                if (prev instanceof AssistantMessage && Assert.isNotEmpty(((AssistantMessage) prev).getToolCalls())) {
                    if (toolCallId == null || hasToolCallId((AssistantMessage) prev, toolCallId)) {
                        return i;
                    }
                }

                if (!(prev instanceof ToolMessage) && !isObservation(prev)) {
                    break;
                }
            }
        } else if (isObservation(msg)) {
            for (int i = startIdx - 1; i >= minIdx; i--) {
                ChatMessage prev = messages.get(i);
                if (prev instanceof AssistantMessage && Assert.isNotEmpty(((AssistantMessage) prev).getToolCalls())) {
                    return i;
                }

                if (!(prev instanceof ToolMessage) && !isObservation(prev)) {
                    break;
                }
            }
        }

        return startIdx;
    }

    /** 移除无配对源头的孤立工具输出。 */
    private List<ChatMessage> removeDanglingToolOutputs(List<ChatMessage> messages, boolean nativeToolMode) {
        List<ChatMessage> result = new ArrayList<>(messages.size());

        for (int i = 0; i < messages.size(); i++) {
            ChatMessage msg = messages.get(i);

            if (msg instanceof AssistantMessage && Assert.isNotEmpty(((AssistantMessage) msg).getToolCalls())) {
                AssistantMessage assistant = (AssistantMessage) msg;
                List<ChatMessage> toolOutputs = new ArrayList<>();
                int j = i + 1;
                for (; j < messages.size(); j++) {
                    ChatMessage next = messages.get(j);
                    if (next instanceof ToolMessage || (nativeToolMode && isTextObservation(next))) {
                        toolOutputs.add(next);
                    } else {
                        break;
                    }
                }

                List<ToolCall> calls = assistant.getToolCalls();
                boolean allWithIds = true;
                boolean allWithoutIds = true;
                Set<String> requiredCallIds = new LinkedHashSet<>();
                for (ToolCall tc : calls) {
                    String id = normalizeToolCallId(tc.getId());
                    allWithIds &= id != null;
                    allWithoutIds &= id == null;
                    if (id != null && !requiredCallIds.add(id)) {
                        allWithIds = false; // 重复 ID 不能可靠配对
                    }
                }

                List<ToolMessage> nativeOutputs = toolOutputs.stream()
                        .filter(m -> m instanceof ToolMessage)
                        .map(m -> (ToolMessage) m)
                        .collect(Collectors.toList());
                List<ToolMessage> matched = new ArrayList<>();
                boolean validGroup = false;

                if (allWithIds) {
                    Map<String, ToolMessage> byId = new java.util.LinkedHashMap<>();
                    boolean duplicate = false;
                    for (ToolMessage output : nativeOutputs) {
                        String id = normalizeToolCallId(output.getToolCallId());
                        // 兼容历史行为：无关结果由合法化阶段清理，不使完整调用组整体失效。
                        if (id == null || !requiredCallIds.contains(id)) {
                            continue;
                        }
                        if (byId.put(id, output) != null) {
                            duplicate = true;
                            break;
                        }
                    }
                    validGroup = !duplicate && byId.size() == requiredCallIds.size();
                    if (validGroup) {
                        for (String id : requiredCallIds) {
                            matched.add(byId.get(id));
                        }
                    }
                } else if (allWithoutIds && nativeOutputs.size() == calls.size()) {
                    // Gemini 等方言不提供 call id：按函数名与出现顺序配对，不改变原始顺序。
                    validGroup = true;
                    for (int k = 0; k < calls.size(); k++) {
                        ToolCall call = calls.get(k);
                        ToolMessage output = nativeOutputs.get(k);
                        if (normalizeToolCallId(output.getToolCallId()) != null
                                || !sameToolName(call.getName(), output.getName())) {
                            validGroup = false;
                            break;
                        }
                        matched.add(output);
                    }
                }

                if (validGroup) {
                    result.add(msg);
                    result.addAll(matched);
                    // native 模式下可能存在文本格式的 Observation（模式切换遗留或协议层注入），
                    // 它们被收集到 toolOutputs 但不在 matched 中，需追加保留，避免上下文信息丢失。
                    if (nativeToolMode) {
                        for (ChatMessage output : toolOutputs) {
                            if (output instanceof UserMessage && isTextObservation(output)) {
                                result.add(output);
                            }
                        }
                    }
                }

                i = j - 1;
                continue;
            }

            if (msg instanceof ToolMessage) {
                // 原生 ToolMessage 必须依附于前一条 Assistant(tool_calls)。
                continue;
            }
            // native 模式下独立的文本 Observation（非连续于 Assistant(tool_calls) 的）
            // 仍需保留：它们可能携带有效信息，不应静默丢弃。

            // 过滤真正的空壳 AssistantMessage；有思考内容的完整消息不是空壳。
            if (msg instanceof AssistantMessage) {
                AssistantMessage am = (AssistantMessage) msg;
                if (Assert.isEmpty(am.getText())
                        && !am.hasThinking()
                        && Assert.isEmpty(am.getToolCalls())
                        && !am.hasMedia()) {
                    continue;
                }
            }

            result.add(msg);
        }

        return result;
    }

    /** 比较工具调用名与输出名是否一致。 */
    private boolean sameToolName(String callName, String outputName) {
        return callName != null && callName.equals(outputName);
    }

    /** 判断 AssistantMessage 是否包含 ReAct Action 文本。 */
    private boolean isTextAction(AssistantMessage message) {
        return CompressionUtil.isTextAction(message);
    }

    /** 规范化 tool_call_id（空串转 null）。 */
    private String normalizeToolCallId(String id) {
        if (id == null || id.trim().isEmpty()) {
            return null;
        }
        return id;
    }

    /** 检查 AssistantMessage 的 tool_calls 中是否存在指定 ID。 */
    private boolean hasToolCallId(AssistantMessage assistantMessage, String toolCallId) {
        if (toolCallId == null) {
            return false;
        }
        for (ToolCall tc : assistantMessage.getToolCalls()) {
            if (toolCallId.equals(tc.getId())) {
                return true;
            }
        }

        return false;
    }

    /**
     * 单条消息硬上限兜底：对内容 Token 数超过 {@code perMessageCap} 的单条消息做头尾截断。
     *
     * <p>消息级压缩（裁剪/摘要历史）无法解决“单条消息自身超过上下文窗口”的问题——
     * 例如工具读取了一个超大文件或二进制流，产生一条数十万 Token 的 ToolMessage。
     * 此时无论怎么删别的消息，这一条都会把请求顶爆。故在所有裁剪逻辑之前先做内容级截断。</p>
     *
     * <p>仅处理文本型消息；多模态消息（含图片块等）跳过，避免破坏 ContentBlock 结构。
     * 截断后清除该消息的 {@code META_TOKEN_SIZE} 缓存以触发重算。</p>
     *
     * @return 处理后的消息列表（若发生截断会写回 WorkingMemory）
     */
    private List<ChatMessage> enforcePerMessageCap(ReActTrace trace, List<ChatMessage> messages, int tokenBudget) {
        // 单条消息硬上限：优先使用用户配置的 perMessageCap，否则自动推导。
        // 自动推导：在 max(2000, budget/2) 的基础上，再受 budget/reserved 约束。
        // 注：此处早于 windowBudget 计算，拿不到动态保留值；cap 本为防御性估算，
        // 故采用与 resolveMinReserved 同口径的保守下限：显式值优先，否则回落 MIN_RESERVED_FLOOR，
        // 避免引入对 windowBudget 的循环依赖。
        int cap;
        if (this.perMessageCap > 0) {
            cap = this.perMessageCap;
        } else {
            int reserved = (this.minReservedMessages > 0) ? this.minReservedMessages : MIN_RESERVED_FLOOR;
            int fairShare = tokenBudget / reserved;      // 保留窗口内每条“公平分额”
            int halfWindow = tokenBudget / 2;
            // 上限取 min(半窗口, 公平分额×2)，既不超过半个窗口，又不会挤卡多条保留消息；
            // 再封顶 MAX_AUTO_PER_MESSAGE_CAP（大窗口模型下否则形同虚设）；下限 2000 保障不会把单条截得过碎。
            cap = Math.max(2_000, Math.min(MAX_AUTO_PER_MESSAGE_CAP, Math.min(halfWindow, fairShare * 2)));
        }

        boolean changed = false;
        List<ChatMessage> result = new ArrayList<>(messages.size());

        for (ChatMessage msg : messages) {
            // 初心链消息不截断（system prompt / 用户原始问题需完整保留）
            if (msg.hasMetadata(AgentTrace.META_FIRST)) {
                result.add(msg);
                continue;
            }

            String content = msg.getContent();
            if (msg instanceof AssistantMessage && ((AssistantMessage) msg).isThinkingOnly()) {
                // getContent() 仅表示正文；纯 thinking 消息必须从独立 thinking 通道截断。
                content = ((AssistantMessage) msg).getThinking();
            }
            if (content == null || content.isEmpty()) {
                result.add(msg);
                continue;
            }

            // 多模态消息跳过（避免破坏图片等非文本块）
            if ((msg instanceof ToolMessage && ((ToolMessage) msg).isMultiModal())
                    || (msg instanceof UserMessage && ((UserMessage) msg).isMultiModal())
                    || (msg instanceof AssistantMessage && ((AssistantMessage) msg).isMultiModal())) {
                result.add(msg);
                continue;
            }

            int contentTokens = ENCODING_FOR_MODEL.countTokens(content);
            if (contentTokens <= cap) {
                result.add(msg);
                continue;
            }

            String truncated = truncateTextToTokens(content, cap, CompressionUtil.localeOf(trace));
            ChatMessage replacement = rebuildWithContent(msg, truncated);
            if (replacement == null) {
                // 无法安全重建（类型不支持）→ 保持原样，交由后续逻辑处理
                result.add(msg);
                continue;
            }

            result.add(replacement);
            changed = true;

            if (log.isWarnEnabled()) {
                log.warn("ReActAgent [{}] single message too large ({} tokens > cap {}), content truncated",
                        trace.getAgentName(), contentTokens, cap);
            }
        }

        if (changed) {
            trace.getWorkingMemory().replaceMessages(result);
            return result;
        }
        return messages;
    }

    /**
     * 重建一条带有新内容的消息，复制原 metadata（但清除 token_size 以触发重算）。
     * 支持的类型：
     * <ul>
     *   <li>{@link ToolMessage} —— 超大单条消息的主要来源（工具读取大文件）</li>
     *   <li>{@link UserMessage} —— 用户直接粘贴超长日志/文件（保留 Observation 前缀，因头部从索引 0 起截断）</li>
     *   <li>{@link AssistantMessage} —— 仅单一正文或单一思考且无扩展字段；混合消息不重建</li>
     * </ul>
     * 其它类型返回 null。
     */
    private ChatMessage rebuildWithContent(ChatMessage origin, String newContent) {
        if (origin instanceof ToolMessage) {
            ToolMessage tm = (ToolMessage) origin;
            if (!hasOnlyPlainTextBlock(tm.getBlocks(), origin.getContent())) {
                return null;
            }
            ToolMessage rebuilt = new ToolMessage(
                    new org.noear.solon.ai.chat.tool.ToolResult(newContent),
                    tm.getName(),
                    tm.getToolCallId(),
                    tm.isReturnDirect());

            copyMetadataExceptTokenSize(origin, rebuilt);
            return rebuilt;
        }

        if (origin instanceof UserMessage) {
            UserMessage user = (UserMessage) origin;
            if (!hasOnlyPlainTextBlock(user.getBlocks(), origin.getContent())) {
                return null;
            }
            UserMessage rebuilt = (UserMessage) ChatMessage.ofUser(newContent);
            copyMetadataExceptTokenSize(origin, rebuilt);
            return rebuilt;
        }

        if (origin instanceof AssistantMessage) {
            AssistantMessage am = (AssistantMessage) origin;
            // 仅允许没有厂商 raw/协议状态/搜索/块扩展的纯文本 Assistant，避免截断时静默丢字段。
            // 注意：am.getContent() 可能为 null（无文本内容时），需独立判空后再调用 equals。
            String amContent = am.getContent();
            if (Assert.isNotEmpty(am.getToolCalls())
                    || Assert.isNotEmpty(am.getToolCallsRaw())
                    || Assert.isNotEmpty(am.getSearchResults())
                    || Assert.isNotEmpty(am.getCitations())
                    || Assert.isNotEmpty(am.getSearchResultsRaw())
                    || Assert.isNotEmpty(am.getBlocks())
                    || am.hasProtocolStates()
                    || am.getReasoningFieldName() != null
                    || !(am.getContentRaw() == null || am.getContentRaw() instanceof String
                    && amContent != null && amContent.equals(am.getContentRaw()))) {
                return null;
            }
            boolean thinkingOnly = am.isThinkingOnly();
            boolean textOnly = !am.hasThinking() && Assert.isNotEmpty(am.getText());
            if (!thinkingOnly && !textOnly) {
                // text + thinking 混合消息，或没有可截断语义文本：保守保持原消息。
                return null;
            }

            AssistantMessage rebuilt = thinkingOnly
                    ? new AssistantMessage("", newContent)
                    : new AssistantMessage(newContent);
            copyMetadataExceptTokenSize(origin, rebuilt);
            return rebuilt;
        }

        return null;
    }

    /** 仅接受空块或由普通字符串工厂生成的单一同内容 TextBlock。 */
    private boolean hasOnlyPlainTextBlock(List<ContentBlock> blocks, String content) {
        if (Assert.isEmpty(blocks)) {
            return true;
        }
        return blocks.size() == 1
                && blocks.get(0) instanceof org.noear.solon.ai.chat.content.TextBlock
                && java.util.Objects.equals(content, blocks.get(0).getContent());
    }

    /**
     * 复制原消息 metadata 到目标消息，跳过 {@link #META_TOKEN_SIZE}（让其按新内容重算）。
     */
    private void copyMetadataExceptTokenSize(ChatMessage origin, ChatMessage target) {
        if (origin instanceof ChatMessageBase && !((ChatMessageBase<?>) origin).hasMetadata()) {
            return;
        }
        Map<String, Object> meta = origin.getMetadata();
        if (meta != null) {
            for (Map.Entry<String, Object> e : meta.entrySet()) {
                if (META_TOKEN_SIZE.equals(e.getKey())) {
                    continue;
                }
                target.addMetadata(e.getKey(), e.getValue());
            }
        }
    }

    /**
     * 将文本按 Token 预算做头尾保留截断（中间插入显式占位）。
     * 以字符切分逼近，再用编码器精确收敛，确保结果不超过 tokenThreshold。
     */
    private String truncateTextToTokens(String text, int tokenThreshold, Locale locale) {
        // 与压缩策略共用同一实现；保留本方法签名供内部及测试反射调用
        return CompressionUtil.truncateHeadTail(text, tokenThreshold, locale);
    }

    /** 估算消息列表（含 systemPrompt）的总 Token 数。 */
    private int estimateTokens(List<ChatMessage> messages, String systemPrompt) {
        int totalTokens = 0;
        for (ChatMessage message : messages) {
            totalTokens += estimateMessageTokens(message) + 4;
        }

        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            totalTokens += ENCODING_FOR_MODEL.countTokens(systemPrompt) + 4;
        }

        return totalTokens + 3;
    }

    /** 估算请求级瞬时计划上下文的 Token 开销。 */
    private int estimatePlanContextTokens(ReActTrace trace) {
        String planContext = PlanContextRenderer.render(trace);
        return Assert.isEmpty(planContext)
                ? 0
                : estimateMessageTokens(ChatMessage.ofUser(planContext)) + 4;
    }

    /**
     * 每次按消息当前内容重新估算 Token 数。
     * 消息内容块和工具调用集合可变，因此不依赖任何持久缓存。
     *
     * <p><b>无副作用</b>：本方法为纯计算，不向消息对象回写任何 metadata，
     * 避免在高频收敛循环中产生无谓写入，以及多线程共享工作记忆时的竞态写入风险。</p>
     */
    private int estimateMessageTokens(ChatMessage message) {
        int count = 0;
        if (message.getContent() != null) {
            count += ENCODING_FOR_MODEL.countTokens(message.getContent());
        }

        if (message instanceof AssistantMessage) {
            AssistantMessage assistant = (AssistantMessage) message;
            // getContent() 只表示正文；thinking 是独立通道，必须单独计入上下文预算。
            if (Assert.isNotEmpty(assistant.getThinking())) {
                count += ENCODING_FOR_MODEL.countTokens(assistant.getThinking());
            }
            if (Assert.isNotEmpty(assistant.getToolCalls())) {
                for (ToolCall tc : assistant.getToolCalls()) {
                    String name = tc.getName() != null ? tc.getName() : "";
                    String args = tc.getArgumentsStr() != null ? tc.getArgumentsStr() : "";
                    count += ENCODING_FOR_MODEL.countTokens(name + args) + 10;
                    count += countTextTokens(tc.getId());
                    count += countTextTokens(tc.getThoughtSignature());
                }
            } else if (Assert.isNotEmpty(assistant.getToolCallsRaw())) {
                // 仅旧 raw-only 消息需要兼容估算；新消息的 typed/raw 双份语义不能重复计费。
                count += ENCODING_FOR_MODEL.countTokens(String.valueOf(assistant.getToolCallsRaw()));
            }
            count += estimateMediaTokens(assistant.getBlocks());
        } else if (message instanceof UserMessage) {
            count += estimateMediaTokens(((UserMessage) message).getBlocks());
        } else if (message instanceof ToolMessage) {
            ToolMessage toolMessage = (ToolMessage) message;
            count += estimateMediaTokens(toolMessage.getBlocks());
            count += countTextTokens(toolMessage.getName());
            count += countTextTokens(toolMessage.getToolCallId());
        }

        return count;
    }

    /** 估算文本 Token 数（null/空返回 0）。 */
    private int countTextTokens(String text) {
        return text == null || text.isEmpty() ? 0 : ENCODING_FOR_MODEL.countTokens(text);
    }

    /**
     * 估算消息中媒体块的 Token 开销。
     * <p>纯 base64 media 的 content 投影为空，但仍会随请求发送，不能记为 0。</p>
     * <p>图片按视觉 token 估算：模型对一张图的计费只和像素有关（Anthropic 为 {@code ⌈w/28⌉ × ⌈h/28⌉}），
     * 与 base64 长度无关——按字符数换算会把一张 300KB 的图估成约 10 万 token，干扰压缩判断。
     * metas 带 width/height 时按公式算（上限 {@link #IMAGE_TOKEN_MAX}），否则按 {@link #IMAGE_TOKEN_DEFAULT} 计。
     * 音频、视频仍按字符长度保守换算（约 4 chars/token）。</p>
     */
    private int estimateMediaTokens(List<ContentBlock> blocks) {
        if (Assert.isEmpty(blocks)) {
            return 0;
        }
        int tokens = 0;
        for (ContentBlock block : blocks) {
            if (!(block instanceof AbsMedia)) {
                continue;
            }
            AbsMedia<?> media = (AbsMedia<?>) block;
            String data = media.getData();
            if (media instanceof ImageBlock && (Utils.isNotEmpty(data) || Utils.isNotEmpty(media.getUrl()))) {
                tokens += estimateImageTokens(media);
            } else if (Utils.isNotEmpty(data)) {
                // base64 体积大，按 4 chars ≈ 1 token 估算，并加 MIME 结构开销
                tokens += Math.max(1, data.length() / 4) + 20;
            } else if (Utils.isNotEmpty(media.getUrl())) {
                tokens += ENCODING_FOR_MODEL.countTokens(media.getUrl()) + 10;
            } else {
                tokens += 8; // 空/截断媒体的占位开销
            }
        }
        return tokens;
    }

    /** 尺寸未知的图片按此估算（略高于标准档上限 1568） */
    static final int IMAGE_TOKEN_DEFAULT = 1600;
    /** 图片 token 估算上限（高分辨率档上限） */
    static final int IMAGE_TOKEN_MAX = 4784;

    /** 单张图片的 token 估算（见 {@link #estimateMediaTokens}） */
    static int estimateImageTokens(AbsMedia<?> media) {
        int width = intMeta(media, "width");
        int height = intMeta(media, "height");
        if (width <= 0 || height <= 0) {
            return IMAGE_TOKEN_DEFAULT;
        }
        long tokens = (long) ((width + 27) / 28) * ((height + 27) / 28);
        return (int) Math.min(tokens, IMAGE_TOKEN_MAX);
    }

    private static int intMeta(AbsMedia<?> media, String key) {
        Object value = media.metas() == null ? null : media.metas().get(key);
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value != null) {
            try {
                return Integer.parseInt(String.valueOf(value).trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    /**
     * 为请求 prepare 阶段的默认指令、Talent 与 ChatInterceptor 动态扩展保留安全余量。
     * 不在此处提前运行扩展逻辑，避免重复激活或产生副作用。
     */
    private int estimateRequestPreparationReserve(ChatModel chatModel, int compressionTokenThreshold) {
        int proportional = (int) Math.ceil(compressionTokenThreshold * REQUEST_PREPARATION_RESERVE_RATIO);
        return Math.max(MIN_REQUEST_PREPARATION_RESERVE,
                Math.min(MAX_REQUEST_PREPARATION_RESERVE, proportional));
    }

    /** 收集生效工具：模型默认工具 + Agent 工具 + 协议工具。 */
    private Collection<FunctionTool> collectEffectiveTools(ChatModel chatModel, ReActTrace trace) {
        Map<String, FunctionTool> effective = new LinkedHashMap<>();
        if (chatModel != null && chatModel.getConfig() != null) {
            putToolsByName(effective, chatModel.getConfig().getDefaultTools());
        }
        putToolsByName(effective, trace.getOptions().getTools());
        putToolsByName(effective, trace.getProtocolTools());
        return effective.values();
    }

    /** 按名称将工具合并到目标 Map。 */
    private void putToolsByName(Map<String, FunctionTool> target, Collection<FunctionTool> tools) {
        if (Assert.isEmpty(tools)) {
            return;
        }
        for (FunctionTool tool : tools) {
            if (tool != null) {
                target.put(tool.name(), tool);
            }
        }
    }

    /**
     * 估算 tools 定义（FunctionTool 的 name + description + inputSchema）的 Token 开销。
     * 这些定义在每次 LLM 调用时都会作为请求的一部分发送，属于固定开销。
     */
    private int estimateToolsTokens(Collection<FunctionTool> tools) {
        int tokens = 0;
        for (FunctionTool tool : tools) {
            // name
            if (tool.name() != null) {
                tokens += ENCODING_FOR_MODEL.countTokens(tool.name());
            }
            // description（含 meta 信息）
            if (tool.descriptionAndMeta() != null) {
                tokens += ENCODING_FOR_MODEL.countTokens(tool.descriptionAndMeta());
            }
            // inputSchema（JSON Schema 定义）
            if (tool.inputSchema() != null) {
                tokens += ENCODING_FOR_MODEL.countTokens(tool.inputSchema());
            }
            tokens += 15; // JSON 结构开销（type, function, parameters 等字段）
        }
        return tokens;
    }

    /** 判断消息是否为工具结果或 Observation。 */
    private boolean isObservation(ChatMessage msg) {
        return CompressionUtil.isObservation(msg);
    }

    /** 判断 UserMessage 是否为 Observation 文本。 */
    private boolean isTextObservation(ChatMessage msg) {
        return CompressionUtil.isTextObservation(msg);
    }

    /**
     * 标记静态上下文的边界，为 Dialect 层的 cache_control 提供依据。
     *
     * <p>静态上下文（systemPrompt + tool definitions）在会话中不频繁变化，适合 LLM 原生 Prompt Caching。
     * Dialect 层在构建 HTTP 请求时会根据 ChatOptions 中的 cacheControl/promptCacheKey
     * 自动在系统提示词和工具定义上添加 cache_control 标记。此方法仅输出调试日志辅助验证。</p>
     */
    private void markStaticContextBoundary(ReActTrace trace, String systemPrompt) {
        ReActOptions options = trace.getOptions();
        if (options == null) {
            return;
        }
        ChatModel chatModel = options.getChatModel();
        if (chatModel == null || chatModel.getConfig() == null) {
            return;
        }
        CacheControl cacheControl = chatModel.getConfig().getCacheControl();
        if (cacheControl != null && log.isDebugEnabled()) {
            String cacheType = cacheControl.getType() != null
                    ? "Anthropic cache_control=" + cacheControl.getType()
                    : "OpenAI prompt_cache_key=" + cacheControl.getPromptCacheKey();
            log.debug("ReActAgent [{}] static context boundary marked for LLM prompt caching ({})",
                    trace.getAgentName(), cacheType);
        }
    }

    /** 新摘要中经收敛后仍留在上下文里的（按引用判断） */
    private static List<ChatMessage> retained(List<ChatMessage> newSummaries, List<ChatMessage> compressed) {
        if (newSummaries.isEmpty()) {
            return newSummaries;
        }
        List<ChatMessage> kept = new ArrayList<>(newSummaries.size());
        for (ChatMessage summary : newSummaries) {
            for (ChatMessage m : compressed) {
                if (m == summary) {
                    kept.add(summary);
                    break;
                }
            }
        }
        return kept;
    }

    /**
     * 记录压缩次数，并推送上下文大小事件到流式接收端。
     *
     * <p>{@link #compressContext} 的每个出口都经过这里且只经过一次，故在此统一计数；
     * 计数早于事件构造，使事件快照到的次数已包含本次；没有流式接收端时也计数。
     * 触发压缩时另带压缩指标（触发原因、新摘要 Token、是否截断、是否缺必写节），并输出一行 debug 日志，
     * 用于按真实会话评估各项阈值（gitee IKZUUD）。</p>
     *
     * @param newSummaries 本次新生成且仍在上下文中的摘要（无则为 null）
     * @param summaryUsageAcc 本次压缩的摘要请求用量累加器（无摘要调用时为空指标；可为 null）
     */
    private void pushContextChunk(ReActTrace trace, int msgCount, int tokenCount,
                                  boolean compressed,
                                  int beforeMessageCount, int afterMessageCount,
                                  int beforeTokenCount, int afterTokenCount,
                                  ContextSizeEvent.Trigger trigger,
                                  List<ChatMessage> newSummaries,
                                  Metrics summaryUsageAcc) {
        if (compressed) {
            trace.incrementCompressionCount();
        }

        int summaryTokens = 0;
        boolean summaryTruncated = false;
        boolean summaryIncomplete = false;
        if (newSummaries != null) {
            for (ChatMessage summary : newSummaries) {
                summaryTokens += estimateMessageTokens(summary);
                summaryTruncated |= summary.hasMetadata(CompressionUtil.META_SUMMARY_TRUNCATED);
                summaryIncomplete |= summary.hasMetadata(CompressionUtil.META_SUMMARY_INCOMPLETE);
            }
        }

        // 本次压缩的摘要请求用量：直接取累加器（已由 addCompressionUsage 写入），不再反推指标差值。
        // 没有任何用量时置 null，避免给下游一个“全 0”的假记录。
        Metrics summaryUsage = null;
        if (summaryUsageAcc != null) {
            Metrics used = summaryUsageAcc.snapshot();
            if (used.getTotalTokens() > 0 || used.getPromptTokens() > 0 || used.getCompletionTokens() > 0) {
                summaryUsage = used;
            }
        }

        if (trigger != ContextSizeEvent.Trigger.NONE && log.isDebugEnabled()) {
            log.debug("ReActAgent [{}] compression stats: trigger={}, compressed={}, messages={}->{}, tokens={}->{}, " +
                            "summaryTokens={}, summaryTruncated={}, summaryIncomplete={}, count={}, " +
                            "summaryUsage={}",
                    trace.getAgentName(), trigger, compressed, beforeMessageCount, afterMessageCount,
                    beforeTokenCount, afterTokenCount, summaryTokens, summaryTruncated, summaryIncomplete,
                    trace.getCompressionCount(), summaryUsage);
        }

        if (trace.hasStreamSink()) {
            ChatModel chatModel = trace.getOptions().getChatModel();
            long contextLength = finalContextLength(chatModel);

            trace.pushAgentEvent(new ContextSizeEvent(trace, contextLength, msgCount, tokenCount, compressed,
                    beforeMessageCount, afterMessageCount,
                    beforeTokenCount, afterTokenCount,
                    trigger, summaryTokens, summaryTruncated, summaryIncomplete,
                    summaryUsage));
        }
    }
}