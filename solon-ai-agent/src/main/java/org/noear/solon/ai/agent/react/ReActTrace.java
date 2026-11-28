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
package org.noear.solon.ai.agent.react;

import org.noear.solon.Utils;
import org.noear.solon.ai.agent.Agent;
import org.noear.solon.ai.agent.AgentEvent;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.i18n.AgentI18n;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.history.HistoryRecorder;
import org.noear.solon.ai.agent.team.TeamProtocol;
import org.noear.solon.ai.agent.trace.Metrics;
import org.noear.solon.ai.chat.content.ContentBlock;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.ToolMessage;
import org.noear.solon.ai.chat.message.UserMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.prompt.PromptImpl;
import org.noear.solon.ai.chat.talent.TalentUtil;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.ToolCall;
import org.noear.solon.core.util.Assert;
import org.noear.solon.flow.FlowContext;
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ReAct 运行轨迹记录器 (状态机上下文)
 * <p>负责维护智能体推理过程中的短期记忆、执行路由、消息序列及上下文压缩。</p>
 *
 * @author noear
 * @since 3.8.1
 */
@Preview("3.8.1")
public class ReActTrace implements AgentTrace {
    private static final Logger LOG = LoggerFactory.getLogger(ReActTrace.class);

    /**
     * 运行配置
     */
    private transient ReActAgentConfig config;
    /**
     * 运行选项
     */
    private transient ReActOptions options;
    /**
     * Agent 会话上下文
     */
    private transient AgentSession session;
    /**
     * 协作协议 (如 Team 模式)
     */
    private transient TeamProtocol protocol;
    /**
     * 协议注入的专用工具映射表
     */
    private transient final Map<String, FunctionTool> protocolToolMap = new LinkedHashMap<>();

    /**
     * 智能体名字
     */
    private String agentName;

    /**
     * 运行ID
     */
    private String runId;

    /**
     * 当前回合Id（构造事件时快照到 {@link AbsReActEvent}，每轮推理前由 ReasonTask 重置）
     */
    private String currentTurnId;

    /**
     * 度量指标
     */
    private final Metrics metrics = new Metrics();

    /**
     * 任务开始时间
     */
    private long beginTimeMs;
    /**
     * 任务提示词
     */
    private Prompt originalPrompt;
    /**
     * 工作记忆
     */
    private final Prompt workingMemory = new PromptImpl();

    /**
     * 迭代回合计数器
     */
    private AtomicInteger turnCounter = new AtomicInteger(0);
    /**
     * 工具调用计数器
     */
    private AtomicInteger toolCounter = new AtomicInteger(0);

    /**
     * 连续空响应计数器（仅统计连续；任一有效响应或新一次执行都会归零）
     */
    private transient AtomicInteger emptyRetryCounter = new AtomicInteger(0);

    /**
     * 逻辑路由标识 (REASON, ACTION, END)
     */
    private volatile String route;
    /**
     * 最终回答内容 (Final Answer)
     */
    private volatile String finalAnswer;
    /**
     * 是否异常结束的（只要不是由 ai 输出最终答案的，都算异常）
     */
    private volatile boolean abnormal;
    /**
     * 模型最近一次原始思考内容
     */
    private AssistantMessage lastReasonMessage;

    /**
     * 本次执行已经确认属于最终答案的 media（供 {@link ReActAgent} 收口时合并进最终 AssistantMessage）。
     * <p>由 ReasonTask 的最终响应分支或 ActionTask 的 returnDirect 分支写入；不挂到 lastReason，避免污染中间 tool_call 推理消息。</p>
     */
    private transient List<ContentBlock> finalMediaBlocks;

    /**
     * 正在执行的工具调用 id（原生模式即 ToolCall#getUuid）；仅在工具执行期间有值，不落盘。
     */
    private transient volatile String actingCallId;

    /**
     * 计划
     */
    private final List<String> plans = new CopyOnWriteArrayList<>();
    private int planIndex;

    private final Map<String, Object> extras = new ConcurrentHashMap<>();

    /** 本轮的会话历史记录器（一轮开始时创建，续流沿用） */
    private HistoryRecorder historyRecorder;

    public Map<String, Object> getExtras() {
        return extras;
    }

    public Object getExtra(String key) {
        return extras.get(key);
    }

    public <T> T getExtraAs(String key) {
        return (T) extras.get(key);
    }

    public void setExtra(String key, Object val) {
        extras.put(key, val);
    }

    public ReActTrace() {
        //反序列化用
        this.route = ReActAgent.ID_REASON;
    }

    public static ReActTrace getCurrent(FlowContext context) {
        String traceKey = context.getAs(Agent.KEY_CURRENT_UNIT_TRACE_KEY);
        if (traceKey != null) {
            return context.getAs(traceKey);
        } else {
            return null;
        }
    }

    // --- 生命周期与状态管理 ---

    /**
     * 准备执行环境
     */
    protected void prepare(ReActAgentConfig config, ReActOptions options, AgentSession session, TeamProtocol protocol, String agentName) {
        this.config = config;
        this.agentName = agentName;
        this.options = options;
        this.session = session;
        this.protocol = protocol;
        this.finalAnswer = null;
        this.finalMediaBlocks = null;
        this.abnormal = false;

        //会话恢复：登记旧会话的语言（旧消息中的标记需在所有已知语言中识别；此处早于 activeTalents 写入本轮语言）
        AgentI18n.registerLocaleOf(originalPrompt);

        //空响应计数器按“本次执行”隔离：它计的是连续空响应，续跑（HITL 恢复、无 prompt 恢复）
        //不走 reset(prompt)，若沿用上次的历史值，会让本次首个偶发空响应直接跨过重试上限而误熔断
        this.emptyRetryCounter.set(0);

        //每次执行重置中断状态
        session.pending(false, null);
    }

    protected void activeTalents() {
        if (originalPrompt != null && Assert.isNotEmpty(getOptions().getToolContext())) {
            originalPrompt.attrs().putAll(getOptions().getToolContext());
        }

        //请求语言（Talent 拿不到 trace，经 prompt.locale() 读取；未配置时记下当时的默认语言，续流沿用）
        if (originalPrompt != null) {
            originalPrompt.locale(AgentI18n.resolve(getOptions().getLocale()));
        }

        //设置指令
        StringBuilder talentsInstruction = TalentUtil.activeTalents(options.getModelOptions(), originalPrompt, new StringBuilder());
        if (talentsInstruction.length() > 0) {
            options.setTalentInstruction(talentsInstruction.toString());
        }
    }

    protected void reset(Prompt originalPrompt) {
        Objects.requireNonNull(originalPrompt, "OriginalPrompt cannot be null");

        // 1. 基础计数器重置
        turnCounter.set(0);
        toolCounter.set(0);
        emptyRetryCounter.set(0);

        // 2. 核心状态重置（非常重要，防止直接跳过推理进入上一次的 END 状态）
        this.route = ReActAgent.ID_REASON;
        this.finalAnswer = null;
        this.lastReasonMessage = null;
        this.finalMediaBlocks = null;

        // 3. 结构化数据重置
        plans.clear();
        planIndex = 0;
        workingMemory.clear();
        extras.clear();
        historyRecorder = null;

        // 4. 指标重置（确保单次 Prompt 的 Token 消耗和时长统计准确）
        metrics.reset();

        // 5. 更新原始提示词
        this.originalPrompt = originalPrompt;
        this.beginTimeMs = System.currentTimeMillis();
        this.runId = null;
        this.currentTurnId = null;

        if (LOG.isDebugEnabled()) {
            LOG.debug("Agent [{}] trace reset for a new task.", getAgentName());
        }
    }

    @Override
    public String getRunId() {
        if (runId == null) {
            runId = Utils.uuid();
        }

        return runId;
    }

    /**
     * 获取当前回合Id（不存在时懒生成）
     */
    public String getCurrentTurnId() {
        if (currentTurnId == null) {
            currentTurnId = Utils.uuid();
        }

        return currentTurnId;
    }

    /**
     * 开启新回合并返回新的回合Id
     */
    public String newCurrentTurnId() {
        currentTurnId = Utils.uuid();
        return currentTurnId;
    }

    @Override
    public String getAgentName() {
        return agentName;
    }

    @Override
    public Metrics getMetrics() {
        return metrics;
    }

    @Override
    public long getBeginTimeMs() {
        return beginTimeMs;
    }


    public ReActAgentConfig getConfig() {
        return config;
    }

    public ReActOptions getOptions() {
        return options;
    }

    public AgentSession getSession() {
        return session;
    }

    /**
     * 获取流程快照快照
     */
    public FlowContext getContext() {
        if (session != null) {
            return session.getContext();
        } else {
            return null;
        }
    }

    public TeamProtocol getProtocol() {
        return protocol;
    }

    /**
     * 注册协议内置工具
     */
    public void addProtocolTool(FunctionTool tool) {
        protocolToolMap.put(tool.name(), tool);
    }

    public FunctionTool getProtocolTool(String name) {
        return protocolToolMap.get(name);
    }

    public Collection<FunctionTool> getProtocolTools() {
        return protocolToolMap.values();
    }

    @Override
    public Prompt getOriginalPrompt() {
        return originalPrompt;
    }

    /**
     * 本轮的语言（一轮开跑时写入原始提示词，随会话快照保存）
     *
     * <p>语言属于一轮：续流（HITL 审批后继续、中断后恢复）不是新的一轮，据此沿用原来的语言。</p>
     *
     * @return 取不到时为 null（这一轮还没开跑过，或是升级前保存的旧会话）
     * @since 4.2.0
     */
    public @Nullable Locale getRunLocale() {
        return originalPrompt == null ? null : originalPrompt.locale();
    }

    @Override
    public Prompt getWorkingMemory() {
        return workingMemory;
    }

    public int getTurnCount() {
        return turnCounter.get();
    }

    /**
     * 递增回合数
     */
    public int nextTurn() {
        int turn = turnCounter.incrementAndGet();
        if (LOG.isDebugEnabled()) {
            LOG.debug("Agent [{}] proceed to turn: {}", getAgentName(), turn);
        }
        return turn;
    }

    /**
     * @deprecated 4.0 Use {@link #getTurnCount()} instead.
     */
    @Deprecated
    public int getStepCount() {
        return getTurnCount();
    }

    /**
     * @deprecated 4.0 Use {@link #nextTurn()} instead.
     */
    @Deprecated
    public int nextStep() {
        return nextTurn();
    }

    public String getRoute() {
        return route;
    }

    /**
     * 更新路由状态
     */
    public void setRoute(String route) {
        if (LOG.isDebugEnabled()) {
            LOG.debug("Agent [{}] route changed: {} -> {}", getAgentName(), this.route, route);
        }
        this.route = route;
    }


    /**
     * 是否异常结束的（只要不是由 ai 输出最终答案的，都算异常）
     */
    public boolean isAbnormal() {
        return abnormal;
    }

    public String getFinalAnswer() {
        return finalAnswer;
    }


    public void setFinalAnswer(String finalAnswer) {
        this.finalAnswer = finalAnswer;
        this.abnormal = true;
    }

    public void setFinalAnswer(String finalAnswer, boolean abnormal) {
        this.finalAnswer = finalAnswer;
        this.abnormal = abnormal;
    }

    public AssistantMessage getLastReasonMessage() {
        return lastReasonMessage;
    }

    public void setLastReasonMessage(AssistantMessage lastReasonMessage) {
        this.lastReasonMessage = lastReasonMessage;
    }

    /**
     * 正在执行的工具调用 id（原生模式下等于 {@link #getLastReasonMessage()} 中对应 ToolCall 的 uuid，
     * 也即流式工具事件里的 callId）。
     * <p>只在工具执行期间有值（父代理的工具是顺序执行的），其余时间为 null。工具可据此把自己派生的状态
     * （如子会话）关联回发起它的那次调用。</p>
     *
     * @since 4.2.0
     */
    public @Nullable String getActingCallId() {
        return actingCallId;
    }

    /**
     * 由引擎在执行工具前后设置与清空（外部不要调用）。
     *
     * @since 4.2.0
     */
    public void setActingCallId(@Nullable String actingCallId) {
        this.actingCallId = actingCallId;
    }

    public List<ContentBlock> getFinalMediaBlocks() {
        return finalMediaBlocks;
    }

    public void setFinalMediaBlocks(List<ContentBlock> finalMediaBlocks) {
        this.finalMediaBlocks = finalMediaBlocks;
    }

    /**
     * 获取人性化历史记录格式
     */
    public String getFormattedHistory() {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage msg : workingMemory.getMessages()) {
            if (msg instanceof UserMessage) {
                sb.append("[User] ").append(msg.getContent()).append("\n");
            } else if (msg instanceof AssistantMessage) {
                AssistantMessage am = (AssistantMessage) msg;
                if (Assert.isNotEmpty(am.getContent())) {
                    sb.append("[Assistant] ").append(am.getContent()).append("\n");
                }
                if (Assert.isNotEmpty(am.getToolCalls())) {
                    for (ToolCall call : am.getToolCalls()) {
                        sb.append("[Action] ").append(call.getName()).append(": ").append(call.getArguments()).append("\n");
                    }
                }
            } else if (msg instanceof ToolMessage) {
                sb.append("[Observation] ").append(msg.getContent()).append("\n");
            }
        }
        return sb.toString();
    }

    // --- 会话历史记录 ---

    /**
     * 本轮的会话历史记录器（未设置时只记结论）
     */
    HistoryRecorder getHistoryRecorder() {
        if (historyRecorder == null) {
            historyRecorder = new HistoryRecorder();
        }
        return historyRecorder;
    }

    void setHistoryRecorder(HistoryRecorder historyRecorder) {
        this.historyRecorder = historyRecorder;
    }

    /**
     * 记录一个已完成的工具调用批次（由动作节点在批次成套写入工作记忆后调用；记录失败只告警，不影响推理）
     *
     * @since 4.2.0
     */
    public void recordHistoryBatch(AssistantMessage reason, List<ChatMessage> results) {
        String style = config == null ? null : config.getStyle().name();
        getHistoryRecorder().onBatch(session, getRunId(), style, reason, results);
    }

    /**
     * 给本轮中断时补写的收尾答复（如取消消息）打历史标记，使被中断的一轮仍能按本轮记录档位回放已完成的工具过程
     * （由宿主在写入会话前调用；答复应带本轮 runId；可在执行线程之外调用，标记失败只告警）
     *
     * @since 4.2.0
     */
    public void sealHistory(AssistantMessage message) {
        getHistoryRecorder().sealInterrupted(message);
    }

    /**
     * 增加工具调用计数
     */
    public void incrementToolCallCount() {
        toolCounter.incrementAndGet();
    }

    /**
     * 获取已触发的工具调用总数
     */
    public int getToolCallCount() {
        return toolCounter.get();
    }

    public AtomicInteger getEmptyRetryCounter() {
        return emptyRetryCounter;
    }

    //------------------

    /**
     * 判断是否存在计划
     */
    public boolean hasPlans() {
        return !plans.isEmpty();
    }

    /**
     * 获取当前执行计划
     */
    public List<String> getPlans() {
        return Collections.unmodifiableList(plans);
    }

    /**
     * 设置或重置计划
     *
     * @param newPlans 计划列表
     */
    public void setPlans(Collection<String> newPlans) {
        this.plans.clear();

        if (options.isPlanningMode()) {
            if (Assert.isNotEmpty(newPlans)) {
                // 过滤空行并修剪
                newPlans.stream()
                        .filter(Objects::nonNull)
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .forEach(this.plans::add);
            }

            if (LOG.isDebugEnabled()) {
                LOG.debug("Agent [{}] plans updated, total plans: {}", getAgentName(), plans.size());
            }
        }
    }

    /**
     * 添加单条计划步骤
     */
    public void addPlan(String step) {
        if (Assert.isNotEmpty(step)) {
            plans.add(step.trim());
        }
    }

    public int getPlanIndex() {
        return planIndex;
    }

    public void setPlanIndex(int planIndex) {
        this.planIndex = planIndex;
    }

    /**
     * 获取格式化的计划文本 (用于注入 System Prompt)
     */
    public String getFormattedPlans() {
        if (plans.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < plans.size(); i++) {
            sb.append(i + 1).append(". ").append(plans.get(i)).append("\n");
        }
        return sb.toString();
    }

    /**
     * 获取当前的执行进度描述
     */
    public String getPlanProgress() {
        if (plans.isEmpty()) {
            return "";
        }
        // 基于当前已执行的回合数推测进度（仅作为模型参考）
        return String.format("Total Plans: %d, Current Turn: %d", plans.size(), getTurnCount());
    }

    //--------------

    /**
     * 是否存在流式 sink（业务侧优先用此方法，避免直接触碰 {@link ReActOptions#getStreamSink()}）
     */
    public boolean hasStreamSink() {
        return options != null && options.getStreamSink() != null;
    }

    /**
     * 流式订阅是否已取消（无 sink 时视为 true）
     */
    public boolean isStreamCancelled() {
        if (hasStreamSink()) {
            return options.getStreamSink().isCancelled();
        } else {
            return true;
        }
    }

    /**
     * 推送流块（统一安全投递：判空 / cancelled / 异常吞掉）
     */
    public void pushAgentEvent(AgentEvent event) {
        try {
            if (isStreamCancelled()) {
                return;
            }

            options.getStreamSink().next(event);
        } catch (Throwable e) {
            // 忽略投递异常，避免影响主流程；debug 便于排查订阅端问题
            if (LOG.isDebugEnabled()) {
                LOG.debug("Failed to push agent chunk: {}", event != null ? event.getClass().getSimpleName() : null, e);
            }
        }
    }
}
