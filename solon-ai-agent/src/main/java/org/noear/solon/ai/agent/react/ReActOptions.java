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

import org.noear.solon.ai.agent.AgentEvent;
import org.noear.solon.ai.agent.session.SessionRuns;
import org.noear.solon.ai.agent.AgentSystemPrompt;
import org.noear.solon.ai.agent.history.HistoryPolicies;
import org.noear.solon.ai.agent.history.HistoryPolicy;
import org.noear.solon.ai.agent.i18n.AgentI18n;
import org.noear.solon.ai.chat.CacheControl;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.ModelOptionsAmend;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.core.util.RankEntity;
import org.noear.solon.core.util.SnelUtil;
import org.noear.solon.flow.FlowContext;
import org.noear.solon.lang.NonSerializable;
import org.noear.solon.lang.Preview;
import reactor.core.publisher.FluxSink;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * ReAct 智能体运行选项
 * <p>用于动态控制推理过程中的深度、重试策略及拦截行为</p>
 *
 * @author noear
 * @since 3.8.1
 */
@Preview("3.8.1")
public class ReActOptions implements NonSerializable {
    private final Map<String, Object> attrs = new ConcurrentHashMap<>();

    /** 智能体职责描述（用于模型识别角色） */
    private String role;
    /** 智能体指令描述（用于模型识别指令） */
    private String instruction;
    /** 提示词模板（语言由 locale 决定，默认中文） */
    private AgentSystemPrompt<ReActTrace> systemPrompt = ReActSystemPromptDefault.getDefault();
    /** 语言环境 */
    private Locale locale;

    /**
     * @since 4.0.4
     */
    public Map<String, Object> getAttrs() {
        return attrs;
    }

    public Object getAttr(String key) {
        return attrs.get(key);
    }

    public <T> T getAttrAs(String key) {
        return (T) attrs.get(key);
    }

    public void setAttr(String key, Object val) {
        attrs.put(key, val);
    }

    //------------

    private transient FluxSink<AgentEvent> streamSink;
    private transient Consumer<ReActTrace> reasonStartObserver;
    private transient boolean deferredPromptMessages;

    void setReasonStartObserver(Consumer<ReActTrace> observer, boolean deferredPromptMessages) {
        this.reasonStartObserver = observer;
        this.deferredPromptMessages = deferredPromptMessages;
    }

    /** 本请求的正文由推理开始钩子写入，不会继承到下一轮。 */
    public boolean hasDeferredPromptMessages() {
        return deferredPromptMessages;
    }

    /** 首次推理尚未结算程序正文，不抢先追加另一批通知。 */
    public boolean isDeferredPromptPending() {
        return deferredPromptMessages && reasonStartObserver != null;
    }

    /** 请求级结算点：预处理通过后、模型调用前。 */
    public void notifyReasonStart(ReActTrace trace) {
        if (reasonStartObserver != null) {
            Consumer<ReActTrace> observer = reasonStartObserver;
            reasonStartObserver = null;
            observer.accept(trace);
        }
    }

    /**
     * 执行推理的基础模型
     */
    private ChatModel chatModel;

    /**
     * 工具调用上下文（透传给 FunctionTool）
     */
    private final ModelOptionsAmend<?, ReActInterceptor> modelOptions = new ModelOptionsAmend<>();

    private String talentInstruction;

    /**
     * 最大推理回合数（0 或负数表示不限；到上限的那一回合停用工具，让模型用文字收尾）
     */
    private int maxTurns = 0;

    /**
     * 最大重试次数
     */
    private int maxRetries = 3;
    /**
     * 重试延迟基础时间（毫秒）
     */
    private long retryDelayMs = 1000L;
    /**
     * 会话回溯窗口大小
     */
    private int sessionWindowSize = 8;
    /**
     * 会话历史策略（null 表示 simple，即旧行为）
     */
    private HistoryPolicy historyPolicy;
    /**
     * 输出格式约束 (JSON Schema)
     */
    private String outputSchema;

    /**
     * 反馈模式（允许主动寻求外部帮助/反馈）
     */
    private boolean feedbackMode = false;
    private Function<ReActTrace, String> feedbackDescriptionProvider;
    private Function<ReActTrace, String> feedbackReasonDescriptionProvider;
    /**
     * 规划模式（推理前先制定计划）
     */
    private boolean planningMode = false;
    private Function<ReActTrace, String> planningInstructionProvider;


    public ReActOptions(ChatModel chatModel) {
        this.chatModel = chatModel;
    }

    private ReActOptions() {

    }

    /**
     * 浅拷贝选项实例
     */
    protected ReActOptions copy() {
        ReActOptions tmp = new ReActOptions();
        tmp.attrs.putAll(this.attrs);
        tmp.modelOptions.putAll(modelOptions);

        tmp.role = role;
        tmp.instruction = instruction;
        tmp.systemPrompt = systemPrompt;
        tmp.locale = locale;

        tmp.chatModel = chatModel;
        tmp.maxTurns = maxTurns;
        tmp.maxRetries = maxRetries;
        tmp.retryDelayMs = retryDelayMs;
        tmp.sessionWindowSize = sessionWindowSize;
        tmp.historyPolicy = historyPolicy;
        tmp.outputSchema = outputSchema;

        tmp.feedbackMode = feedbackMode;
        tmp.feedbackDescriptionProvider = feedbackDescriptionProvider;
        tmp.feedbackReasonDescriptionProvider = feedbackReasonDescriptionProvider;
        tmp.planningMode = planningMode;
        tmp.planningInstructionProvider = planningInstructionProvider;
        //tmp.talentInstruction = talentInstruction;
        // streamSink 为运行时注入字段，不参与配置拷贝

        return tmp;
    }

    protected void setStreamSink(FluxSink<AgentEvent> streamSink) {
        this.streamSink = streamSink;
    }

    /**
     * 本次请求已被取消（运行时状态，不参与拷贝与持久化）
     */
    private transient volatile boolean cancelled;
    /**
     * 取消来自宿主的「停止」（{@link SessionRuns#claim}）：收尾答复由停止方补写
     */
    private transient volatile boolean claimed;

    /**
     * 标记本次请求已被取消（由请求的取消句柄调用）
     *
     * @param claimed 是否为宿主的停止（否则是程序停流，如新输入顶掉旧轮次）
     */
    protected void markCancelled(boolean claimed) {
        if (claimed) {
            this.claimed = true;
        }
        this.cancelled = true;
    }

    /**
     * 清掉取消状态（同一请求再次订阅前调用：取消属于一次执行，不带到下一次）
     */
    protected void clearCancelled() {
        this.cancelled = false;
        this.claimed = false;
    }

    /**
     * 本次请求是否被宿主停止（已取消且来源是 {@link SessionRuns#claim}）
     *
     * @since 4.2.0
     */
    public boolean isClaimed() {
        return cancelled && claimed;
    }

    /**
     * 本次请求是否已被取消（取消只打断执行线程，工具可能吞掉中断位，推理与动作节点以此为准）
     *
     * @since 4.2.0
     */
    public boolean isCancelled() {
        return cancelled;
    }

    public FluxSink<AgentEvent> getStreamSink() {
        return streamSink;
    }


    // --- 配置注入 (Protected) ---

    protected void setRole(String role) { this.role = role; }

    protected void setInstruction(String instruction) {
        this.instruction = instruction;
    }

    protected void setSystemPrompt(AgentSystemPrompt<ReActTrace> val) {
        this.systemPrompt = val;
    }

    protected void setLocale(Locale locale) {
        this.locale = locale;
    }

    protected void setChatModel(ChatModel chatModel) {
        this.chatModel = chatModel;
    }

    /**
     * 设置容错策略
     */
    protected void setRetryConfig(int maxRetries, long retryDelayMs) {
        this.maxRetries = Math.max(1, maxRetries);
        this.retryDelayMs = Math.max(500, retryDelayMs);
    }

    /**
     * 设置容错策略
     */
    protected void setRetryConfig(int maxRetries) {
        this.maxRetries = Math.max(1, maxRetries);
    }

    /**
     * 设置会话回溯深度
     */
    protected void setSessionWindowSize(int sessionWindowSize) {
        this.sessionWindowSize = Math.max(0, sessionWindowSize);
    }

    /**
     * 设置会话历史策略（null 表示 simple）
     *
     * @since 4.2.0
     */
    protected void setHistoryPolicy(HistoryPolicy historyPolicy) {
        this.historyPolicy = historyPolicy;
    }

    protected void setMaxTurns(int val) {
        this.maxTurns = val;
    }

    protected void setOutputSchema(String val) {
        this.outputSchema = val;
    }


    protected void setTalentInstruction(String talentInstruction) {
        this.talentInstruction = talentInstruction;
    }

    protected void setPlanningMode(boolean planningMode) {
        this.planningMode = planningMode;
    }

    protected void setPlanningInstructionProvider(Function<ReActTrace, String> provider) {
        this.planningInstructionProvider = provider;
    }

    protected void setFeedbackMode(boolean feedbackMode) {
        this.feedbackMode = feedbackMode;
    }

    protected void setFeedbackDescriptionProvider(Function<ReActTrace, String> provider) {
        this.feedbackDescriptionProvider = provider;
    }

    protected void setFeedbackReasonDescriptionProvider(Function<ReActTrace, String> provider) {
        this.feedbackReasonDescriptionProvider = provider;
    }

    // --- 参数获取 (Public) ---

    public String getRole() { return role; }

    public String getInstruction() {
        return instruction;
    }

    /**
     * 系统提示词生成器（本轮生效的，含请求级覆盖；用于按同一配置再发起一次请求）
     *
     * @since 4.3.0
     */
    public AgentSystemPrompt<ReActTrace> getSystemPrompt() {
        return systemPrompt;
    }

    /**
     * 根据当前上下文获取动态渲染的系统提示词
     */
    public String getSystemPromptFor(ReActTrace trace, FlowContext context) {
        String prompt = systemPrompt.getSystemPrompt(trace);
        if (prompt == null) {
            return prompt;
        }

        if (context != null) {
            // 动态渲染模板（如解析 #{user_name}）
            prompt = SnelUtil.render(prompt, context.vars());
        }

        // Talent 级指令（增加一个子标题，强化感知）
        if (trace.getOptions().getTalentInstruction() != null) {
            //sb.append("\n## 补充业务准则\n");
            prompt = prompt + "\n" + trace.getOptions().getTalentInstruction() + "\n";
        }

        return prompt;
    }

    /**
     * 获取语言环境（配置驱动：显式设置优先，否则用默认语言，默认中文）
     *
     * @see AgentI18n#getDefaultLocale()
     */
    public Locale getLocale() {
        return locale == null ? AgentI18n.getDefaultLocale() : locale;
    }

    /**
     * 是否显式设置了 locale（未设置时，作为团队成员会继承团队的语言）
     *
     * @since 4.2
     */
    public boolean isLocaleExplicit() {
        return locale != null;
    }

    public FunctionTool getTool(String name) {
        return modelOptions.tool(name);
    }

    public Collection<FunctionTool> getTools() {
        return modelOptions.tools();
    }

    public Map<String, Object> getToolContext() {
        return modelOptions.toolContext();
    }

    public CacheControl getCacheControl() {
        return modelOptions.cacheControl();
    }

    public ChatModel getChatModel() {
        return chatModel;
    }

    public ModelOptionsAmend<?, ReActInterceptor> getModelOptions() {
        return modelOptions;
    }

    public String getTalentInstruction() {
        return talentInstruction;
    }

    public Collection<RankEntity<ReActInterceptor>> getInterceptors() {
        return modelOptions.interceptors();
    }

    /**
     * 最大推理回合数（0 或负数表示不限）
     */
    public int getMaxTurns() {
        return maxTurns;
    }

    /**
     * @deprecated 4.0 Use {@link #getMaxTurns()} instead.
     */
    @Deprecated
    public int getMaxSteps() {
        return getMaxTurns();
    }

    /**
     * @deprecated 4.3.0 此方法已无用
     */
    @Deprecated
    public boolean isAutoRethink() {
        return true;
    }

    public int getMaxRetries() {
        return maxRetries;
    }

    public long getRetryDelayMs() {
        return retryDelayMs;
    }

    public int getSessionWindowSize() {
        return sessionWindowSize;
    }

    /**
     * 会话历史策略（不为 null；未设置时为 simple）
     *
     * @since 4.2.0
     */
    public HistoryPolicy getHistoryPolicy() {
        return historyPolicy == null ? HistoryPolicies.simple() : historyPolicy;
    }

    public String getOutputSchema() {
        return outputSchema;
    }

    public boolean isPlanningMode() {
        return planningMode;
    }

    public String getPlanningInstruction(ReActTrace trace) {
        if (planningInstructionProvider != null) {
            return planningInstructionProvider.apply(trace);
        } else {
            return null;
        }
    }


    public boolean isFeedbackMode() {
        return feedbackMode;
    }

    public String getFeedbackDescription(ReActTrace trace) {
        if (feedbackDescriptionProvider == null) {
            return null;
        }

        return feedbackDescriptionProvider.apply(trace);
    }

    public String getFeedbackReasonDescription(ReActTrace trace) {
        if (feedbackReasonDescriptionProvider == null) {
            return null;
        }

        return feedbackReasonDescriptionProvider.apply(trace);
    }
}