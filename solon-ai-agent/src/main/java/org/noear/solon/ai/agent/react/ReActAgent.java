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
package org.noear.solon.ai.agent.react;

import org.noear.solon.Utils;
import org.noear.solon.ai.agent.*;
import org.noear.solon.ai.agent.history.*;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.react.task.*;
import org.noear.solon.ai.agent.team.TeamProtocol;
import org.noear.solon.ai.agent.team.TeamTrace;
import org.noear.solon.ai.agent.trace.Metrics;
import org.noear.solon.ai.agent.util.FeedbackTool;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.ChatSession;
import org.noear.solon.ai.chat.ModelOptionsAmend;
import org.noear.solon.ai.chat.content.ContentBlock;
import org.noear.solon.ai.chat.content.TextBlock;
import org.noear.solon.ai.chat.event.ChatEventDefault;
import org.noear.solon.ai.chat.event.ChatEventType;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.talent.Talent;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.ToolProvider;
import org.noear.solon.ai.chat.tool.ToolSchemaUtil;
import org.noear.solon.ai.i18n.AiI18n;
import org.noear.solon.core.util.Assert;
import org.noear.solon.core.util.RankEntity;
import org.noear.solon.flow.*;
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Type;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * ReAct (Reason + Act) 协同推理智能体
 *
 * <p>该智能体实现了经典 ReAct 推理模式：通过【思考(Thought) -> 动作(Act) -> 观察(Observation)】的循环，
 * 使 LLM 能够使用外部工具解决复杂任务。其核心是一个基于 Solon Flow 构建的计算图。</p>
 *
 * <p>执行流程：</p>
 * <pre>
 * Start -> [Plan (可选)] -> [Reason (决策)] --(Action意图)--> [Action (执行工具)] --(结果回传)--> Reason
 * |
 * (结束意图) --> End
 * </pre>
 *
 * @author noear
 * @since 3.8.1
 */
@Preview("3.8.1")
public class ReActAgent implements Agent<ReActRequest, ReActResponse> {
    public final static String ID_REASON = "reason";
    public final static String ID_ACTION = "action";

    private static final Logger LOG = LoggerFactory.getLogger(ReActAgent.class);
    /** 没有挂上下文压缩时，历史预算按压缩的缺省口径计算 */
    private static final ContextCompressionInterceptor DEFAULT_COMPRESSION = new ContextCompressionInterceptor();

    private final ReActAgentConfig config;

    private final ReasonTask reasonTask;
    private final ActionTask actionTask;

    public ReActAgent(ReActAgentConfig config) {
        Objects.requireNonNull(config, "Missing config!");
        this.config = config;

        reasonTask = new ReasonTask(config, this);
        actionTask = new ActionTask(config);
    }

    public ReActAgentConfig getConfig() {
        return config;
    }

    public ChatModel getModel() {
        return config.getDefaultOptions().getChatModel();
    }

    /**
     * 获取会话中的执行轨迹
     */
    public @Nullable ReActTrace getTrace(AgentSession session) {
        return session.getContext().getAs(config.getTraceKey());
    }

    @Override
    public String name() {
        return config.getName();
    }

    @Override
    public String role() {
        if (config.getDefaultOptions().getRole() == null) {
            return config.getName();
        }

        return config.getDefaultOptions().getRole();
    }

    @Override
    public AgentProfile profile() {
        return config.getProfile();
    }

    private ReActRequest promptDo(Prompt prompt) {
        return new ReActRequest(this, prompt);
    }

    @Override
    public ReActRequest prompt(Prompt prompt) {
        return promptDo(prompt);
    }

    @Override
    public ReActRequest prompt(String prompt) {
        if (prompt == null) {
            return promptDo(null);
        } else {
            return promptDo(Prompt.of(prompt));
        }
    }

    @Override
    public ReActRequest prompt() {
        return promptDo(null);
    }

    @Override
    public AssistantMessage call(Prompt prompt, AgentSession session) throws Throwable {
        return this.call(prompt, session, null);
    }

    /**
     * 本轮的默认语言（请求显式指定的语言在其后生效，优先于它）
     *
     * <p>语言属于一轮，在一轮开始时定一次：</p>
     * <ul>
     *     <li>新任务：用智能体配置的语言，不沿用同一会话上一轮的语言</li>
     *     <li>续流（空提示词）：沿用被中断那一轮的语言（见 {@link ReActTrace#getRunLocale()}），取不到时用智能体配置的语言</li>
     * </ul>
     *
     * @return 智能体未配置语言时可能为 null（即全局默认语言）
     */
    Locale runLocaleOf(@Nullable ReActTrace trace, @Nullable Prompt prompt) {
        if (trace != null && Prompt.isEmpty(prompt)) {
            Locale locale = trace.getRunLocale();
            if (locale != null) {
                return locale;
            }
        }

        ReActOptions defaults = config.getDefaultOptions();
        return defaults.isLocaleExplicit() ? defaults.getLocale() : null;
    }

    protected ReActTrace getTrace(FlowContext context) {
        ReActTrace trace = context.getAs(config.getTraceKey());
        if (trace == null) {
            trace = new ReActTrace();
            context.put(config.getTraceKey(), trace);
        }
        return trace;
    }

    /**
     * 智能体核心调用流程：管理会话上下文、痕迹记录与拦截器触发
     */
    protected AssistantMessage call(Prompt prompt, AgentSession session, ReActOptions options) throws Throwable {
        final FlowContext context = session.getContext();
        final TeamProtocol protocol = context.getAs(Agent.KEY_PROTOCOL);
        final TeamTrace parentTeamTrace = TeamTrace.getCurrent(context);

        // 初始化或恢复推理痕迹 (Trace)
        final ReActTrace trace = getTrace(context);

        if (options == null) {
            options = config.getDefaultOptions().copy();

            if (parentTeamTrace == null) {
                //本轮语言（与 ReActRequest 同一规则；团队成员不在此处理，由下方继承团队的语言）
                options.setLocale(runLocaleOf(trace, prompt));
            }
        }

        if (parentTeamTrace != null) {
            //传递流控
            options.setStreamSink(parentTeamTrace.getOptions().getStreamSink());

            //继承团队的语言（成员自己显式设置的优先）
            if (options.isLocaleExplicit() == false) {
                options.setLocale(parentTeamTrace.getOptions().getLocale());
            }
        }

        //添加必要的工具上下文
        options.getToolContext().put(ChatSession.ATTR_SESSIONID, session.getSessionId());
        //请求语言：工具方法声明 String __locale 参数即可拿到（与 __cwd 一样由工具上下文注入）
        options.getToolContext().put(AiI18n.ATTR_LOCALE, AiI18n.toTag(options.getLocale()));

        trace.prepare(config, options, session, protocol, config.getName());

        //把本次运行绑到执行线程：停止后会话立即空闲，新一轮会换掉 trace 的 options，旧线程据此仍认得自己的取消状态
        trace.bindRun(options);
        try {
            return callBound(prompt, session, options, context, protocol, parentTeamTrace, trace);
        } finally {
            trace.unbindRun();
        }
    }

    private AssistantMessage callBound(Prompt prompt, AgentSession session, ReActOptions options, FlowContext context,
                                       TeamProtocol protocol, TeamTrace parentTeamTrace, ReActTrace trace) throws Throwable {

        if (protocol != null) {
            protocol.injectAgentTools(session.getContext(), this, trace::addProtocolTool);
        }


        final HistoryPolicy historyPolicy = options.getHistoryPolicy();
        boolean historyDeferred = false;

        if (Prompt.isEmpty(prompt)) {
            // 可能是恢复执行（之前中断的）
            prompt = trace.getOriginalPrompt();

            if (Prompt.isEmpty(prompt)) {
                LOG.warn("Prompt is empty!");
                return ChatMessage.ofAssistant("");
            }
        } else {
            // 新任务（重置相关数据）
            // 尚未结算的程序正文既不写对话历史，也不进可续流的快照。
            trace.reset(options.hasDeferredPromptMessages() ? prompt.copy().replaceMessages(null) : prompt);
            prompt.attrs().computeIfAbsent(ChatSession.ATTR_SESSIONID, (k) -> session.getSessionId());

            // 本轮记录到什么程度（团队成员不写会话，只记结论）
            trace.setHistoryRecorder(parentTeamTrace == null
                    ? HistoryRecorder.begin(historyPolicy, session)
                    : new HistoryRecorder());

            // 1. 是否加载历史上下文（短期记忆）：策略要按当前工具集清洗历史，
            //    等技能激活、工具就位后再加载（仍放在本轮用户消息之前）
            historyDeferred = parentTeamTrace == null
                    && trace.getWorkingMemory().isEmpty()
                    && options.getSessionWindowSize() > 0;

            if (!options.hasDeferredPromptMessages()) {
                appendPromptMessages(trace, session, prompt, parentTeamTrace == null);
            }

            //更新下快照（记录上面的数据）
            session.updateSnapshot();
        }

        //添加计划模式（要在激活才能之前）
        if (trace.getOptions().isPlanningMode()) {
            trace.getOptions().getModelOptions().talentAdd(new PlanTalent(trace));
        }

        //如果提示词没问题，开始激活才能
        trace.activeTalents();

        //添加模式工具
        if (trace.getOptions().isFeedbackMode()) {
            trace.getOptions().getModelOptions().toolAdd(FeedbackTool.getTool(
                    trace.getOptions().getFeedbackDescription(trace),
                    trace.getOptions().getFeedbackReasonDescription(trace),
                    trace.getOptions().getLocale()));
        }


        if (historyDeferred) {
            loadHistory(trace, session, historyPolicy);
        }

        // 拦截器：任务开始事件
        for (RankEntity<ReActInterceptor> item : options.getInterceptors()) {
            if (item.target.isEnabled()) {
                item.target.onAgentStart(trace);
            }
        }

        if (trace.hasStreamSink()) {
            trace.pushAgentEvent(new RunStartEvent(trace));
        }

        if (trace.getSession().isPending() == false) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("ReActAgent [{}] start thinking... Prompt: {}", config.getName(), prompt.getUserContent());
            }

            long startTime = System.currentTimeMillis();
            Metrics metricsBaseline = trace.getMetrics().snapshot();
            try {
                // 核心执行：基于计算图进行循环推理
                context.with(KEY_CURRENT_UNIT_TRACE_KEY, config.getTraceKey(), () -> {
                    evalDo(trace, context);
                });
            } catch (Throwable e) {
                //取消引起的异常（如动作节点补齐本批结果后抛出）不是失败：照常收尾
                if (trace.isCancelled() == false) {
                    throw e;
                }
                LOG.debug("ReActAgent [{}] cancelled: {}", config.getName(), e.toString());
            } finally {
                // 累计本次活跃执行片段的性能指标（不包含任务挂起等待时间）
                long duration = System.currentTimeMillis() - startTime;
                trace.getMetrics().addTotalDuration(duration);

                if (LOG.isDebugEnabled()) {
                    LOG.debug("ReActAgent [{}] finished. Duration: {}ms, Turns: {}, Tools: {}",
                            config.getName(), duration, trace.getTurnCount(), trace.getToolCallCount());
                }

                // 父一级团队轨迹
                if (parentTeamTrace != null) {
                    // 只汇总本次执行增量，避免恢复执行时重复累计历史用量
                    parentTeamTrace.getMetrics().addMetrics(trace.getMetrics().deltaSince(metricsBaseline));
                }
            }
        } else {
            //如果有挂起
            if (trace.getFinalAnswer() == null) {
                trace.setFinalAnswer(session.getPendingReason());
            }
        }

        if (trace.isTakenOver()) {
            //已被新一轮接管：trace 与会话都属于新一轮，不再收尾
            return ChatMessage.ofAssistant("");
        }

        String result = trace.getFinalAnswer();

        // 结果回填
        if (Assert.isNotEmpty(config.getOutputKey())) {
            context.put(config.getOutputKey(), result);
        }

        // 终态保留 media（生图 / media-only / returnDirect 工具产出），避免 finalAnswer 纯字符串把图丢掉
        final AssistantMessage assistantMessage = buildFinalAssistantMessage(result, trace);
        assistantMessage.addMetadata(AgentTrace.META_RUN_ID, trace.getRunId());
        trace.getHistoryRecorder().seal(assistantMessage, session); //历史标记（元数据不会发给模型）

        if (parentTeamTrace == null) {
            // 与停止方写取消消息互斥：「是否已停止」只判一次，判定与写入之间不会被对方插进来
            // （否则同一轮会出现结论与收尾答复并存）
            trace.withClosingLock(() -> {
                // 被停止：停止方已写下本轮的收尾答复（它先写消息、后停流），或取消来自停止；
                // 程序停流不算：已得到的答复照常写入（与改动前一致）
                boolean stopped = trace.isClaimed() || trace.findClosing(session) != null;
                if (stopped) {
                    // 收尾答复由停止方写；这里只补齐或重新标记（停止之后才完成的工具批次、更完整的半截文本）
                    trace.closeInterrupted(session, result);
                } else if (Assert.isNotEmpty(result) || assistantMessage.hasMedia()) {
                    // media-only 时 result 可能为空，仍需落 Session / WorkingMemory
                    session.addMessage(assistantMessage);
                    trace.getWorkingMemory().addMessage(assistantMessage);
                }
            });
        } else if ((Assert.isNotEmpty(result) || assistantMessage.hasMedia()) && trace.isCancelled() == false) {
            // 团队成员不写会话，也没有收尾答复
            trace.getWorkingMemory().addMessage(assistantMessage);
        }

        session.updateSnapshot();

        if (trace.isAbnormal()) {
            //非 ai 结束的，要补位
            if (trace.hasStreamSink()) {
                trace.pushAgentEvent(new ReasonDeltaEvent(trace,  ChatEventDefault.of(ChatEventType.TEXT_DELTA)
                        .text(assistantMessage.getContent())
                        .build()));
                trace.pushAgentEvent(new ReasonDeltaEvent(trace,  ChatEventDefault.of(ChatEventType.TEXT_END)
                        .build()));
            }
        }

        // 拦截器：任务结束事件
        for (RankEntity<ReActInterceptor> item : options.getInterceptors()) {
            if (item.target.isEnabled()) {
                item.target.onAgentEnd(trace);
            }
        }

        if (LOG.isInfoEnabled()) {
            LOG.info("ReActAgent [{}] finished, abnormal:{}, finalAnswer: {}", config.getName(), trace.isAbnormal(), assistantMessage.getContent());
        }

        return assistantMessage;
    }

    static void appendPromptMessages(ReActTrace trace, AgentSession session, Prompt prompt, boolean record) {
        for (ChatMessage message : prompt.getMessages()) {
            message.addMetadata(AgentTrace.META_RUN_ID, trace.getRunId());
            if (record) {
                session.addMessage(message);
            }
            message.addMetadata(AgentTrace.META_FIRST, 1);
            trace.getWorkingMemory().addMessage(message);
        }
    }

    /**
     * 按历史策略加载历史，放到工作记忆最前面（本轮用户消息之前）
     *
     * <p>所有策略都走这里（含缺省 simple）。策略加载失败时告警并退回 simple；
     * simple 自己失败则本轮不带历史，不影响本轮执行。</p>
     */
    private void loadHistory(ReActTrace trace, AgentSession session, HistoryPolicy policy) {
        ReActOptions options = trace.getOptions();

        Set<String> toolNames = new HashSet<>();
        for (FunctionTool tool : options.getTools()) {
            toolNames.add(tool.name());
        }
        for (FunctionTool tool : trace.getProtocolTools()) {
            toolNames.add(tool.name());
        }

        //历史预算与上下文压缩同口径（压缩比例、缺省上下文长度都按实际挂上的压缩拦截器）
        ContextCompressionInterceptor compression = DEFAULT_COMPRESSION;
        for (RankEntity<ReActInterceptor> item : options.getInterceptors()) {
            if (item.target instanceof ContextCompressionInterceptor && item.target.isEnabled()) {
                compression = (ContextCompressionInterceptor) item.target;
                break;
            }
        }

        HistoryLoadContext ctx = new HistoryLoadContext(session, options.getSessionWindowSize(),
                config.getStyle().name(), toolNames::contains,
                compression.getTokenThreshold(options.getChatModel()), trace.getRunId());

        List<ChatMessage> history;
        try {
            history = policy.load(ctx);
        } catch (Throwable e) {
            HistoryPolicy fallback = HistoryPolicies.simple();
            if (policy == fallback) {
                LOG.warn("ReActAgent [{}] load history failed by policy {}, no history this run: {}",
                        config.getName(), policy, e.toString());
                return;
            }

            LOG.warn("ReActAgent [{}] load history failed by policy {}, fallback to simple: {}",
                    config.getName(), policy, e.toString());
            try {
                history = fallback.load(ctx);
            } catch (Throwable e2) {
                LOG.warn("ReActAgent [{}] load history failed by fallback simple, no history this run: {}",
                        config.getName(), e2.toString());
                return;
            }
        }

        if (Assert.isEmpty(history)) {
            return;
        }

        List<ChatMessage> messages = new ArrayList<>(history.size() + trace.getWorkingMemory().getMessages().size());
        for (ChatMessage message : history) {
            message.addMetadata(AgentTrace.META_FIRST, 1); //初心
            messages.add(message);
        }
        messages.addAll(trace.getWorkingMemory().getMessages());
        trace.getWorkingMemory().replaceMessages(messages);
    }

    /**
     * 构造终态 AssistantMessage：最终输出只保留通用文本和媒体。
     * <p>推理内容、工具调用、搜索结果、引用以及方言协议状态属于执行过程，
     * 不应随最终答案继续进入会话历史或被下一个方言回放。</p>
     */
    private AssistantMessage buildFinalAssistantMessage(String result, ReActTrace trace) {
        String text = result == null ? "" : result;
        List<ContentBlock> finalBlocks = new ArrayList<>();

        // ReasonTask / ActionTask 只在确认本次执行已进入 END 时写入终态 media。
        // 不读取 lastReason：它可能只是带 tool_call 的中间响应，不能据此猜测 media 是否应对外返回。
        List<ContentBlock> finalMedia = trace.getFinalMediaBlocks();
        if (finalMedia != null) {
            for (ContentBlock block : finalMedia) {
                if (block != null && !(block instanceof TextBlock)) {
                    finalBlocks.add(block);
                }
            }
        }

        if (!text.isEmpty() && !finalBlocks.isEmpty()) {
            finalBlocks.add(0, TextBlock.of(text));
        }

        return new AssistantMessage(text, "", null,
                finalBlocks.isEmpty() ? null : finalBlocks);
    }

    /**
     * ReAct 调度执行
     */
    private void evalDo(ReActTrace trace, FlowContext context) throws Throwable {
        if (Assert.isEmpty(trace.getRoute())) {
            trace.setRoute(ReActAgent.ID_REASON);
        }


        while (true) {
            if (trace.getSession().isPending() || trace.isTakenOver()) {
                break;
            }

            if (ReActAgent.ID_REASON.equals(trace.getRoute())) {
                reasonTask.run(trace, context);
            } else if (ReActAgent.ID_ACTION.equals(trace.getRoute())) {
                actionTask.run(trace, context);
            } else {
                break;
            }
        }
    }

    /// //////////// Builder 模式 ////////////

    public static Builder of(ChatModel chatModel) {
        return new Builder(chatModel);
    }

    public static class Builder {
        private final ReActAgentConfig config;

        public Builder(ChatModel chatModel) {
            this.config = new ReActAgentConfig(chatModel);
        }

        public Builder then(Consumer<Builder> consumer) {
            consumer.accept(this);
            return this;
        }

        public Builder style(ReActStyle style) {
            config.setStyle(style);
            return this;
        }

        public Builder name(String name) {
            config.setName(name);
            return this;
        }

        public Builder role(String role) {
            config.getDefaultOptions().setRole(role);
            return this;
        }

        public Builder profile(AgentProfile profile) {
            config.setProfile(profile);
            return this;
        }

        public Builder profile(Consumer<AgentProfile> profileConsumer) {
            profileConsumer.accept(config.getProfile());
            return this;
        }

        public Builder instruction(String instruction) {
            config.getDefaultOptions().setInstruction(instruction);
            return this;
        }

        public Builder instruction(Function<ReActTrace, String> instruction) {
            config.getDefaultOptions().setSystemPrompt(ReActSystemPrompt.builder().instruction(instruction).build());
            return this;
        }

        public Builder systemPrompt(AgentSystemPrompt<ReActTrace> systemPrompt) {
            config.getDefaultOptions().setSystemPrompt(systemPrompt);
            return this;
        }

        public Builder locale(Locale locale) {
            config.getDefaultOptions().setLocale(locale);
            return this;
        }

        /**
         * 定义 LLM 输出中的任务结束标识符
         */
        public Builder finishMarker(String val) {
            config.setFinishMarker(val);
            return this;
        }

        public Builder modelOptions(Consumer<ModelOptionsAmend<?, ReActInterceptor>> chatOptions) {
            chatOptions.accept(config.getDefaultOptions().getModelOptions());
            return this;
        }

        /**
         * @since 4.0.4
         */
        public Builder attr(String name, Object val) {
            config.getDefaultOptions().setAttr(name, val);
            return this;
        }

        /**
         * @since 4.0.4
         */
        public Builder attrs(Map<String, Object> vals) {
            if(Utils.isNotEmpty(vals)) {
                config.getDefaultOptions().getAttrs().putAll(vals);
            }
            return this;
        }

        public Builder retryConfig(int maxRetries) {
            config.getDefaultOptions().setRetryConfig(maxRetries);
            return this;
        }

        public Builder retryConfig(int maxRetries, long retryDelayMs) {
            config.getDefaultOptions().setRetryConfig(maxRetries, retryDelayMs);
            return this;
        }

        /**
         * 单次任务允许的最大推理回合数（0 或负数表示不限；到上限时停用工具，让模型用文字收尾）
         */
        public Builder maxTurns(int val) {
            config.getDefaultOptions().setMaxTurns(val);
            return this;
        }

        /**
         * @deprecated 4.3.0 此方法已无用
         */
        @Deprecated
        public Builder autoRethink(boolean val) {
            return this;
        }

        public Builder outputKey(String val) {
            config.setOutputKey(val);
            return this;
        }

        public Builder outputSchema(String val) {
            config.getDefaultOptions().setOutputSchema(val);
            return this;
        }

        public Builder outputSchema(Type type) {
            config.getDefaultOptions().setOutputSchema(ToolSchemaUtil.buildOutputSchema(type));
            return this;
        }

        public Builder sessionWindowSize(int val) {
            config.getDefaultOptions().setSessionWindowSize(val);
            return this;
        }

        /**
         * 会话历史策略（缺省 simple；见 {@link HistoryPolicies}）
         *
         * @since 4.2.0
         */
        public Builder historyPolicy(HistoryPolicy val) {
            config.getDefaultOptions().setHistoryPolicy(val);
            return this;
        }


        public Builder defaultTalentAdd(Talent... talents) {
            config.getDefaultOptions().getModelOptions().talentAdd(talents);
            return this;
        }

        public Builder defaultTalentAdd(Talent talent, int index) {
            config.getDefaultOptions().getModelOptions().talentAdd(index, talent);
            return this;
        }

        public Builder defaultToolAdd(FunctionTool... tools) {
            config.getDefaultOptions().getModelOptions().toolAdd(tools);
            return this;
        }

        public Builder defaultToolAdd(Collection<FunctionTool> tools) {
            config.getDefaultOptions().getModelOptions().toolAdd(tools);
            return this;
        }

        public Builder defaultToolAdd(ToolProvider toolProvider) {
            config.getDefaultOptions().getModelOptions().toolAdd(toolProvider);
            return this;
        }


        public Builder defaultToolContextPut(String key, Object value) {
            config.getDefaultOptions().getModelOptions().toolContextPut(key, value);
            return this;
        }

        public Builder defaultToolContextPut(Map<String, Object> objectsMap) {
            config.getDefaultOptions().getModelOptions().toolContextPut(objectsMap);
            return this;
        }

        public Builder defaultInterceptorAdd(ReActInterceptor... vals) {
            for (ReActInterceptor val : vals) {
                config.getDefaultOptions().getModelOptions().interceptorAdd(0, val);
            }

            return this;
        }

        public Builder defaultInterceptorAdd(int index, ReActInterceptor val) {
            config.getDefaultOptions().getModelOptions().interceptorAdd(index, val);
            return this;
        }

        /**
         * 规划模式（推理前先制定计划）
         */
        public Builder planningMode(boolean val) {
            config.getDefaultOptions().setPlanningMode(val);
            return this;
        }


        public Builder planningInstruction(Function<ReActTrace, String> provider) {
            config.getDefaultOptions().setPlanningInstructionProvider(provider);
            return this;
        }

        public Builder planningInstruction(String instruction) {
            config.getDefaultOptions().setPlanningInstructionProvider(t -> instruction);
            return this;
        }

        /**
         * 反馈模式（允许主动寻求外部帮助/反馈）
         */
        public Builder feedbackMode(boolean val) {
            config.getDefaultOptions().setFeedbackMode(val);
            return this;
        }

        public Builder feedbackDescription(String description) {
            config.getDefaultOptions().setFeedbackDescriptionProvider(t -> description);
            return this;
        }

        public Builder feedbackDescription(Function<ReActTrace, String> provider) {
            config.getDefaultOptions().setFeedbackDescriptionProvider(provider);
            return this;
        }

        public Builder feedbackReasonDescription(String description) {
            config.getDefaultOptions().setFeedbackReasonDescriptionProvider(t -> description);
            return this;
        }

        public Builder feedbackReasonDescription(Function<ReActTrace, String> provider) {
            config.getDefaultOptions().setFeedbackReasonDescriptionProvider(provider);
            return this;
        }

        public ReActAgent build() {
            if (config.getName() == null) {
                config.setName("react_agent");
            }

            return new ReActAgent(config);
        }
    }
}