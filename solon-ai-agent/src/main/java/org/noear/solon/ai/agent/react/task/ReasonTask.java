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
package org.noear.solon.ai.agent.react.task;

import org.noear.solon.Utils;
import org.noear.solon.ai.agent.Agent;
import org.noear.solon.ai.agent.exception.LlmNoReturnException;
import org.noear.solon.ai.agent.i18n.AgentI18n;
import org.noear.solon.ai.agent.i18n.AgentI18nKeys;
import org.noear.solon.ai.agent.history.HistoryRecorder;
import org.noear.solon.ai.agent.react.*;
import org.noear.solon.ai.agent.react.intercept.compress.CompressionUtil;
import org.noear.solon.ai.chat.ChatOptions;
import org.noear.solon.ai.chat.ChatRequestDesc;
import org.noear.solon.ai.chat.ChatResponse;
import org.noear.solon.ai.chat.content.ContentBlock;
import org.noear.solon.ai.chat.content.TextBlock;
import org.noear.solon.ai.chat.event.ChatEvent;
import org.noear.solon.ai.chat.event.ChatEventGroup;
import org.noear.solon.ai.chat.event.ChatEventType;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.util.RetryTask;
import org.noear.solon.core.util.Assert;
import org.noear.solon.core.util.RankEntity;
import org.noear.solon.flow.FlowContext;
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;
import org.noear.solon.net.http.HttpResponseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Exceptions;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ReAct 推理任务 (Reasoning)
 * <p>核心职责：组装上下文发起请求，解析模型意图（Action/Final Answer），并执行路由分发。</p>
 *
 * @author noear
 * @since 3.8.1
 */
@Preview("3.8.1")
public class ReasonTask {
    private static final Logger LOG = LoggerFactory.getLogger(ReasonTask.class);

    private final ReActAgentConfig config;
    private final ReActAgent agent;

    public ReasonTask(ReActAgentConfig config, ReActAgent agent) {
        this.config = config;
        this.agent = agent;
    }

    public String name() {
        return ReActAgent.ID_REASON;
    }

    public void run(ReActTrace trace, FlowContext context) throws Throwable {
        if(Agent.ID_END.equals(trace.getRoute())){
            //有可能在 action 的拦截里，要求终止
            return;
        }

        if (trace.isCancelled()) {
            //已被取消（工具可能吞掉了中断位）：不再发起推理，也不写最终答案（收尾答复由中断方写）；
            //已被新一轮接管时路由属于新一轮，不能改（调度循环据接管状态退出）
            if (trace.isTakenOver() == false) {
                trace.setRoute(Agent.ID_END);
            }
            return;
        }

        if (LOG.isDebugEnabled()) {
            if (trace.getOptions().isPlanningMode()) {
                String planDesc = "";
                if (trace.hasPlans() && trace.getPlanIndex() < trace.getPlans().size()) {
                    planDesc = " | Plan[" + (trace.getPlanIndex() + 1) + "]: " + trace.getPlans().get(trace.getPlanIndex());
                }
                LOG.debug("ReActAgent [{}] reasoning... Turn: {}/{}{}",
                        config.getName(), trace.getTurnCount() + 1, trace.getOptions().getMaxTurns(), planDesc);
            } else {
                LOG.debug("ReActAgent [{}] reasoning... Turn: {}/{}",
                        config.getName(), trace.getTurnCount() + 1, trace.getOptions().getMaxTurns());
            }
        }

        // [逻辑 1: 回合上限] maxTurns <= 0 表示不限。用完上限后再给一个收尾回合：停用工具、让模型用文字总结；
        // 收尾回合也没收住（如空响应重试顺延）时直接结束
        int currentTurn = trace.nextTurn();
        int maxTurns = trace.getOptions().getMaxTurns();
        if (maxTurns > 0 && currentTurn > maxTurns + 1) {
            endAtMaxTurns(trace, maxTurns);
            return;
        }
        final boolean lastTurn = trace.isMaxTurnsReached();

        // [逻辑 2: 提示词工程] 组装「稳定」系统提示词（会话级不变量）：系统角色、输出格式约束及协议指令。
        // 执行计划进度看板属于「回合级易变」内容，作为瞬时消息追加到消息列表末尾，
        // 以保证 system prompt 作为可缓存前缀块（prompt caching）跨回合稳定命中。
        StringBuilder systemPromptBuf = new StringBuilder();
        String baseSp = trace.getOptions().getSystemPromptFor(trace, context);
        if (baseSp != null) {
            systemPromptBuf.append(baseSp);
        }

        if (Assert.isNotEmpty(trace.getOptions().getOutputSchema())) {
            trace.getOptions().getChatModel().getDialect().prepareOutputSchemaInstruction(
                    trace.getOptions().getOutputSchema(),
                    systemPromptBuf);
        }

        if (trace.getProtocol() != null) {
            trace.getProtocol().injectAgentInstruction(context, agent, trace.getOptions().getLocale(),
                    systemPromptBuf);
        }

        if (LOG.isDebugEnabled()) {
            LOG.debug("ReActAgent SystemPrompt rendered for trace [{}]: {}", trace.getAgentName(), systemPromptBuf);
        }

        //开始新建回合标记
        trace.newCurrentTurnId();

        // [逻辑 2.1: 上下文预处理] 在消息组装前触发，允许拦截器压缩 WorkingMemory
        for (RankEntity<ReActInterceptor> entity : trace.getOptions().getInterceptors()) {
            if (entity.target.isEnabled()) {
                entity.target.onReasonStart(trace, systemPromptBuf);
            }
        }

        if (Agent.ID_END.equals(trace.getRoute()) || trace.isTakenOver()) {
            return;
        }

        if (trace.isCancelled()) {
            trace.setRoute(Agent.ID_END);
            return;
        }

        trace.getOptions().notifyReasonStart(trace);
        // 延迟正文写入可能阻塞；期间收到停止时不再发起模型请求。
        if (trace.isCancelled()) {
            trace.setRoute(Agent.ID_END);
            return;
        }
        String systemPromptStr = systemPromptBuf.toString();

        if (trace.hasStreamSink()) {
            trace.pushAgentEvent(new ReasonStartEvent(trace, systemPromptStr));
        }

        // [逻辑 3: 模型交互] 执行物理请求并触发模型响应相关的拦截器
        long startMs = System.currentTimeMillis();
        ChatResponse response = callWithRetry(trace, systemPromptStr, lastTurn);
        if(response == null || trace.getSession().isPending()){
            trace.setRoute(Agent.ID_END);
            return;
        }

        final AssistantMessage responseMessage = response.getMessage();

        if(responseMessage == null){
            trace.setRoute(Agent.ID_END);
            return;
        }

        if (response.getUsage() != null) {
            trace.getMetrics().addUsage(response.getUsage());
            logCacheUsage(trace, response);
        }

        // 触发推理审计事件（传递原始消息对象）
        long durationMs = System.currentTimeMillis() - startMs;
        for (RankEntity<ReActInterceptor> item : trace.getOptions().getInterceptors()) {
            if (item.target.isEnabled()) {
                item.target.onReasonEnd(trace, response, responseMessage, durationMs);
            }
        }

        if (trace.hasStreamSink()) {
            trace.pushAgentEvent(new ReasonEndEvent(trace, response, responseMessage, durationMs));
        }

        if(trace.getSession().isPending()){
            return;
        }

        // 容错处理：模型响应内容、工具调用与媒体均为空时，引导其重新生成
        // 纯生图等 media-only 响应不算空，避免被当成空响应重试
        // 注：text 用 trim 判定，纯空白（如 "\n\n"）等价于空，否则会 END 出一个空白答案
        //
        // 【保留原因】不要用 callWithRetry 里的 response.isEmpty()（第 472 行）替代本段：
        // 1) isEmpty() 判断整体载荷，拦不住纯空白正文，会在不重试的非流式路径下 END 出空白答案；
        // 2) 本段同时服务于流式与非流式两条路径（位于 callWithRetry 返回之后），且承担
        //    「格式修正/自我反思提示注入」的业务功能，删掉即丢失空响应重试能力。
        if (Assert.isBlank(responseMessage.getText())
                && Assert.isEmpty(responseMessage.getToolCalls())
                && !responseMessage.hasMedia()) {
            if (trace.getEmptyRetryCounter().incrementAndGet() < 3) {
                //做3次重复
                LOG.warn("ReActAgent[{}] responseMessage is empty: {}", trace.getAgentName(), responseMessage);

                if (responseMessage.hasThinking()) {
                    trace.getWorkingMemory().addMessage(responseMessage); //保留思考上下文，避免下一轮失忆
                    int retryCount = trace.getEmptyRetryCounter().get();
                    String formatFixPrompt = AgentI18n.fmt(trace.getOptions().getLocale(), AgentI18nKeys.REACT_REASON_FORMAT_FIX,
                            "turn", currentTurn, "attempt", retryCount);
                    trace.getWorkingMemory().addMessage(ChatMessage.ofUser(formatFixPrompt));
                } else {
                    // 反思机制：模型返回完全空响应（无内容、无工具调用）时， 通过自我反思提示引导模型回溯任务目标、审视历史轨迹并重新输出
                    int retryCount = trace.getEmptyRetryCounter().get();
                    String reflectPrompt = AgentI18n.fmt(trace.getOptions().getLocale(), AgentI18nKeys.REACT_REASON_REFLECT,
                            "turn", currentTurn, "attempt", retryCount) + "\n";
                    trace.getWorkingMemory().addMessage(ChatMessage.ofUser(reflectPrompt));
                }

                trace.setRoute(ReActAgent.ID_REASON);
            } else {
                // 软上限变硬：重试耗尽仍空，直接 END，避免 route 保持 REASON 而每回合空转调模型直到 maxTurns。
                LOG.warn("ReActAgent[{}] empty response persists after {} retries, ending.",
                        trace.getAgentName(), trace.getEmptyRetryCounter().get());
                trace.setRoute(Agent.ID_END);

                // 纯思考轮（只有 reasoning 没有 Final Answer）时，思考内容其实已流式输出给前端，
                // 再用兜底文案覆盖会造成“内容都出来了却报未返回有效内容”的割裂；此处降级用思考内容作答。
                String thinkingFallback = responseMessage.getThinking();
                if (Assert.isBlank(thinkingFallback)) {
                    trace.setFinalAnswer(AgentI18n.get(trace.getOptions().getLocale(), AgentI18nKeys.REACT_REASON_EMPTY_EXHAUSTED));
                } else {
                    trace.setFinalAnswer(thinkingFallback.trim(), false);
                }
            }

            return;
        } else {
            trace.getEmptyRetryCounter().set(0);
        }

        // [逻辑 3.5: 思考事件] 提取思考内容并触发 onThought 事件
        final String clearContent = responseMessage.hasContent() ? responseMessage.getText() : "";
        final String thoughtContent;

        if (trace.getConfig().getStyle() == ReActStyle.NATIVE_TOOL) {
            // 原生工具模式：非思考模式 LLM 的 getReasoning 可能为空，需回退到 extractThought
            thoughtContent = Utils.isNotEmpty(responseMessage.getThinking())
                    ? responseMessage.getThinking()
                    : extractThought(trace, clearContent);
        } else {
            // 文本结构模式：按 ReAct 协议 "Thought:" 解析
            thoughtContent = extractThought(trace, clearContent);
        }

        // 触发思考事件（合并原 onReasonEnd + onThought）
        for (RankEntity<ReActInterceptor> item : trace.getOptions().getInterceptors()) {
            if (item.target.isEnabled()) {
                item.target.onThought(trace, thoughtContent, responseMessage);
            }
        }

        if(trace.getSession().isPending()){
            return;
        }

        trace.setLastReasonMessage(responseMessage);

        // [逻辑 4: 路由分发 - 基于原生工具调用协议]
        if (Assert.isNotEmpty(responseMessage.getToolCalls())) {
            if (lastTurn) {
                // 收尾回合已停用工具，模型仍要调用：不执行。同一条消息里写了总结就用它作答，没写才报回合用尽
                if (Assert.isNotBlank(clearContent)) {
                    trace.setRoute(Agent.ID_END);
                    trace.setFinalAnswer(clearContent, false);
                } else {
                    endAtMaxTurns(trace, maxTurns);
                }
                return;
            }
            trace.setRoute(ReActAgent.ID_ACTION);
            return;
        }

        // [逻辑 5: 路由判断 - 文本 ReAct 协议解析]
        if (trace.getConfig().getStyle() == ReActStyle.NATIVE_TOOL) {
            // 有文本，或仅有媒体（如生图）时，均视为有效最终输出
            if (Assert.isNotEmpty(clearContent) || responseMessage.hasMedia()) {
                if (responseMessage.hasMedia()) {
                    setFinalMediaBlocks(trace, responseMessage);
                }
                trace.setRoute(Agent.ID_END);
                trace.setFinalAnswer(clearContent, false);
                return;
            }
        }

        // [逻辑 6: 决策流控]

        // 决策基准采用 clearContent，确保不受 <think> 标签内干扰词影响

        // 1. 优先 Action：模型偶发同轮输出 Action + Final Answer 时，必须先执行工具（HITL 也依赖进 Action）
        if (clearContent.contains("Action:")) {
            String actionPart = clearContent.substring(clearContent.indexOf("Action:"));
            if (actionPart.length() > 7) {
                if (lastTurn) {
                    endAtMaxTurns(trace, maxTurns);
                    return;
                }
                trace.setRoute(ReActAgent.ID_ACTION);
                return;
            }
        }
        
        // 2. 任务结束（Finish）
        if (clearContent.contains(config.getFinishMarker())) {
            if (responseMessage.hasMedia()) {
                setFinalMediaBlocks(trace, responseMessage);
            }
            trace.setRoute(Agent.ID_END);
            trace.setFinalAnswer(extractFinalAnswer(clearContent), false);
            return;
        }

        // 3. 兜底逻辑：既无明确工具调用也无完成标识，视为直接回复 Final Answer
        if (responseMessage.hasMedia()) {
            setFinalMediaBlocks(trace, responseMessage);
        }
        trace.setRoute(Agent.ID_END);
        trace.setFinalAnswer(extractFinalAnswer(clearContent), false);
    }

    private void endAtMaxTurns(ReActTrace trace, int maxTurns) {
        LOG.warn("ReActAgent [{}] reached max turns: {}", config.getName(), maxTurns);
        trace.setRoute(Agent.ID_END);
        trace.setFinalAnswer("Agent error: Maximum turns reached (" + maxTurns + ").");
    }

    /** 仅在当前响应已经被判定为最终响应时，提取其媒体内容。 */
    private static void setFinalMediaBlocks(ReActTrace trace, AssistantMessage responseMessage) {
        if (responseMessage == null || responseMessage.getBlocks() == null) {
            return;
        }

        List<ContentBlock> mediaBlocks = new ArrayList<>();
        for (ContentBlock block : responseMessage.getBlocks()) {
            if (block != null && !(block instanceof TextBlock)) {
                mediaBlocks.add(block);
            }
        }

        if (!mediaBlocks.isEmpty()) {
            trace.setFinalMediaBlocks(mediaBlocks);
        }
    }

    private @Nullable ChatResponse callWithRetry(ReActTrace trace, String systemPrompt, boolean lastTurn) throws RuntimeException {
        int maxRetries = trace.getOptions().getMaxRetries();
        final AtomicBoolean streamEmitted = new AtomicBoolean(false);

        try {
            return new RetryTask()
                    .maxRetries(maxRetries)
                    .initialDelayMs(trace.getOptions().getRetryDelayMs())
                    // 流式响应已经对外输出后，重试会造成重复内容；直接保留并抛出原始异常。
                    .retryIf(e -> {
                        // 流式响应已经对外输出后，重试会造成重复内容。
                        if (streamEmitted.get()) {
                            return false;
                        }
                        return isRetryableException(e);
                    })
                    .onRetry((attempt, e) -> {
                        boolean rebuilt = false;
                        for (RankEntity<ReActInterceptor> entity : trace.getOptions().getInterceptors()) {
                            if (!entity.target.isEnabled()) {
                                continue;
                            }
                            try {
                                if (entity.target.onReasonRetry(trace, e, attempt, systemPrompt)) {
                                    rebuilt = true;
                                }
                            } catch (Throwable interceptorError) {
                                LOG.warn("ReActAgent [{}] interceptor [{}] failed during reason retry; " +
                                                "continue with original retry flow",
                                        config.getName(), entity.target.getClass().getName(), interceptorError);
                            }
                        }
                        if (rebuilt) {
                            LOG.info("ReActAgent [{}] context rebuilt before retry {}/{}", config.getName(), attempt, maxRetries);
                        } else {
                            // 400 仅因上下文超限才走到这里；没有收紧上下文就不能原样重发。
                            HttpResponseException http = findCause(e, HttpResponseException.class);
                            if (http != null && http.code() == 400) {
                                throw Exceptions.propagate(e);
                            }
                            LOG.warn("ReActAgent [{}] retry {}/{} due to: {}",
                                    config.getName(), attempt, maxRetries, e.toString());
                        }
                    })
                    .callWithRetry(() -> {
                        //半截文本只记当前这次物理请求流出的正文（文本模式下正文夹着半截 Action 指令，不保留）
                        trace.clearPartialText();
                        final boolean keepPartial = trace.getConfig().getStyle() == ReActStyle.NATIVE_TOOL;
                        // 每次物理请求都重新渲染计划状态，避免重试拦截器修改计划后使用旧看板。
                        List<ChatMessage> messages = buildRequestMessages(trace, systemPrompt,
                                trace.getWorkingMemory().getMessages());
                        if (lastTurn) {
                            // 收尾提示只进请求、不写工作记忆
                            messages.add(ChatMessage.ofUser(AgentI18n.fmt(trace.getOptions().getLocale(),
                                    AgentI18nKeys.REACT_REASON_MAX_TURNS, "max_turns", trace.getOptions().getMaxTurns())));
                        }

                        ChatRequestDesc req = buildRequest(trace, messages, lastTurn);
                        final ChatResponse response;
                        if (trace.hasStreamSink()) {
                            response = req.stream()
                                    .takeUntil(e -> trace.isStreamCancelled() || trace.isCancelled())
                                    .doOnNext(e -> {
                                        if (isRetryUnsafeOutput(e)) {
                                            streamEmitted.set(true);
                                        }

                                        if (e.is(ChatEventType.TEXT_DELTA) && keepPartial) {
                                            trace.appendPartialText(e.getText());
                                        }

                                        if (e.is(ChatEventType.TEXT_START, ChatEventType.TEXT_DELTA, ChatEventType.TEXT_END,
                                                ChatEventType.THINKING_START, ChatEventType.THINKING_DELTA, ChatEventType.THINKING_END,
                                                ChatEventType.MEDIA_DONE)) {
                                            trace.pushAgentEvent(new ReasonDeltaEvent(trace, e));
                                        }
                                    })
                                    .filter(e -> e.is(ChatEventType.RESPONSE_END))
                                    .reduce((a, b) -> a.getType() == ChatEventType.RESPONSE_END ? a : b)
                                    .map(ChatEvent::getResponse)
                                    .block();
                        } else {
                            response = req.call();
                        }

                        if (response == null) {
                            //流中没有终态帧（订阅端取消时 takeUntil 提前完成流），归约结果为 null。
                            //这不是模型故障——重试同样会被立即取消，只会白花调用，
                            //所以直接返回 null，由 run() 以 END 收尾（不写兜底错误文案）。
                            //注意：非流式路径下 isStreamCancelled() 恒为 true（无 sink），必须先判 hasStreamSink()。
                            if (trace.isCancelled() || (trace.hasStreamSink() && trace.isStreamCancelled())) {
                                return null;
                            }

                            throw new LlmNoReturnException("The LLM did not return");
                        }

                        if (trace.isCancelled()) {
                            //响应到了但本次已被取消：不再采用（半截文本保留给中断方）
                            return null;
                        }

                        if (response.isEmpty()) {
                            throw new LlmNoReturnException("The LLM did not return");
                        }
                        trace.clearPartialText();
                        return response;
                    });
        } catch (Throwable e) {
            return handleLastException(trace, e);
        }
    }

    /**
     * 判断是否已经产生不可安全重放的模型输出。
     */
    private boolean isRetryUnsafeOutput(ChatEvent event) {
        return event != null && event.isGroup(
                ChatEventGroup.TEXT,
                ChatEventGroup.THINKING,
                ChatEventGroup.TOOL_CALL,
                ChatEventGroup.SERVER_TOOL,
                ChatEventGroup.MEDIA,
                ChatEventGroup.SAFETY);
    }

    /** 会话里上一次推理所用的模型（只用于缓存命中观测，不落盘） */
    private static final String ATTR_LAST_MODEL = "__reason_last_model";

    /**
     * 缓存命中观测（调试日志）：模型、命中率、是否换模型后的第一个请求。
     * 换模型后第一个请求不命中是正常的（缓存按模型区分），第二个请求起应当回升。
     */
    private static void logCacheUsage(ReActTrace trace, ChatResponse response) {
        if (LOG.isDebugEnabled() == false || trace.getSession() == null) {
            return;
        }

        String model = response.getModel() == null ? "" : response.getModel();
        Object last = trace.getSession().attrs().put(ATTR_LAST_MODEL, model);
        boolean switched = last != null && model.equals(String.valueOf(last)) == false;
        LOG.debug("ReActAgent [{}] usage: model={}, cacheRate={}, firstAfterModelSwitch={}",
                trace.getAgentName(), model, response.getUsage().getCacheRate(), switched);
    }

    private ChatRequestDesc buildRequest(ReActTrace trace, List<ChatMessage> messages, boolean lastTurn) {
        return trace.getOptions().getChatModel()
                .prompt(messages)
                .options(o -> {
                    o.agentName(trace.getAgentName());
                    o.autoToolCall(false);
                    o.toolContextPut(trace.getOptions().getToolContext());

                    for (RankEntity<ReActInterceptor> entity : trace.getOptions().getInterceptors()) {
                        o.interceptorAdd(entity.index, entity.target);
                    }

                    if (trace.getOptions().getOutputSchema() != null) {
                        trace.getOptions().getChatModel().getDialect().prepareOutputFormatOptions(o);
                    }

                    applyRequestOptions(trace, o);

                    if (lastTurn && Assert.isNotEmpty(o.tools())) {
                        // 工具定义照常带上（保住提示词缓存前缀），只禁止调用
                        o.tool_choice("none");
                    }
                });
    }

    /**
     * 推理请求的消息：系统提示 + 工作记忆（中断标记并入紧随的用户消息）+ 计划看板。
     * <p>复用推理请求前缀的请求（如上下文压缩的整段对话模式）也用它组装，保证提示词缓存前缀一致。</p>
     *
     * @param memory 工作记忆消息
     * @since 4.3.0
     */
    public static List<ChatMessage> buildRequestMessages(ReActTrace trace, String systemPrompt, List<ChatMessage> memory) {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.ofSystem(systemPrompt));
        //中断标记并进紧跟它的用户消息（有的服务要求角色严格交替；只改请求副本）
        messages.addAll(HistoryRecorder.foldInterruptedMarkers(memory));

        String planContext = PlanContextRenderer.render(trace);
        if (Assert.isNotEmpty(planContext)) {
            messages.add(ChatMessage.ofUser(planContext));
        }
        return messages;
    }

    /**
     * 推理请求中影响请求体的选项：工具定义（原生工具模式）、模型选项、缓存控制、HTTP 定制。
     * <p>复用推理请求前缀的请求共用它，保证工具定义与顺序一致（工具定义变化会使提示词缓存失效）。
     * 不含拦截器与输出格式。</p>
     *
     * @since 4.3.0
     */
    public static void applyRequestOptions(ReActTrace trace, ChatOptions o) {
        o.httpCustomizeAdd(trace.getOptions().getModelOptions().httpCustomize());

        if (trace.getConfig().getStyle() == ReActStyle.NATIVE_TOOL) {
            o.toolAdd(trace.getOptions().getTools());
            o.toolAdd(trace.getProtocolTools());
        }

        o.optionSet(trace.getOptions().getModelOptions().options());
        if (trace.getOptions().getCacheControl() != null) {
            o.cacheControl(trace.getOptions().getCacheControl());
        }
    }

    private ChatResponse handleLastException(ReActTrace trace, Throwable lastException) {
        // 1. 深度优先判断中断信号
        if (findCause(lastException, InterruptedException.class) != null || trace.isCancelled()) {
            //取消引起的异常（中断位可能已被底层吃掉，如连接被关闭）不是模型故障：不写错误文案
            LOG.debug("Agent execution cancelled or interrupted, aborted.");
            return null;
        }

        // 2. 打印完整异常堆栈
        LOG.warn("ReActAgent [{}] call failed", config.getName(), lastException);

        // 3. 设置终止状态
        trace.setRoute(Agent.ID_END);

        // 已取得 HTTP 响应时按状态码分类，否则按异常链分类。
        LlmErrorEvent.Type type = LlmErrorClassifier.classify(lastException);
        trace.setExtra(LlmErrorEvent.TRACE_ERROR_TYPE_KEY, type);
        pushLlmErrorEvent(trace, type);

        HttpResponseException httpRespEx = findCause(lastException, HttpResponseException.class);
        if (httpRespEx != null) {
            trace.setFinalAnswer(buildHttpErrorMessage(trace.getOptions().getLocale(), httpRespEx.code(), type));
        } else {
            trace.setFinalAnswer(buildExceptionErrorMessage(trace.getOptions().getLocale(), type));
        }

        return null;
    }

    private static void pushLlmErrorEvent(ReActTrace trace, LlmErrorEvent.Type type) {
        if (trace.hasStreamSink()) {
            trace.pushAgentEvent(new LlmErrorEvent(trace, type));
        }
    }

    private static String buildHttpErrorMessage(Locale locale, int code, LlmErrorEvent.Type type) {
        switch (type) {
            case RATE_LIMIT:
                return AgentI18n.fmt(locale, AgentI18nKeys.REACT_REASON_HTTP_RATE_LIMIT, "code", code);
            case UPSTREAM_UNAVAILABLE:
                return AgentI18n.fmt(locale, AgentI18nKeys.REACT_REASON_HTTP_UPSTREAM_UNAVAILABLE, "code", code);
            case SERVER_ERROR:
                return AgentI18n.fmt(locale, AgentI18nKeys.REACT_REASON_HTTP_SERVER_ERROR, "code", code);
            case TIMEOUT:
                return AgentI18n.fmt(locale, AgentI18nKeys.REACT_REASON_HTTP_TIMEOUT, "code", code);
            default:
                return AgentI18n.fmt(locale, AgentI18nKeys.REACT_REASON_HTTP_OTHER, "code", code);
        }
    }


    private static boolean isRetryableException(Throwable e) {
        if (findCause(e, InterruptedException.class) != null) {
            return false;
        }

        HttpResponseException httpRespEx = findCause(e, HttpResponseException.class);
        if (httpRespEx != null) {
            return isRetryableHttpStatus(httpRespEx.code())
                    || (httpRespEx.code() == 400 && CompressionUtil.isPromptTooLongError(httpRespEx));
        }

        LlmErrorEvent.Type type = LlmErrorClassifier.classify(e);
        if (type == LlmErrorEvent.Type.SSL || type == LlmErrorEvent.Type.DNS) {
            return false;
        }
        if (type == LlmErrorEvent.Type.NO_RETURN
                || type == LlmErrorEvent.Type.TIMEOUT
                || type == LlmErrorEvent.Type.CONNECTION
                || type == LlmErrorEvent.Type.CONNECTION_REFUSED
                || type == LlmErrorEvent.Type.NETWORK) {
            return true;
        }

        // 保留历史兼容：上下文压缩、拦截器及 SDK 自定义瞬态异常可能没有统一类型。
        // 已明确识别的配置/鉴权类错误仍应在各自适配层阻止重试。
        return true;
    }

    private static boolean isRetryableHttpStatus(int code) {
        return code == 408 || code == 429
                || code == 500 || code == 502 || code == 503 || code == 504
                || code == 520 || code == 521 || code == 522 || code == 523
                || code == 524 || code == 529;
    }

    private static String buildExceptionErrorMessage(Locale locale, LlmErrorEvent.Type type) {
        switch (type) {
            case NO_RETURN:
                return AgentI18n.get(locale, AgentI18nKeys.REACT_REASON_ERROR_NO_RETURN);
            case SSL:
                return AgentI18n.get(locale, AgentI18nKeys.REACT_REASON_ERROR_SSL);
            case DNS:
                return AgentI18n.get(locale, AgentI18nKeys.REACT_REASON_ERROR_DNS);
            case TIMEOUT:
                return AgentI18n.get(locale, AgentI18nKeys.REACT_REASON_ERROR_TIMEOUT);
            case CONNECTION_REFUSED:
                return AgentI18n.get(locale, AgentI18nKeys.REACT_REASON_ERROR_CONNECTION_REFUSED);
            case CONNECTION:
                return AgentI18n.get(locale, AgentI18nKeys.REACT_REASON_ERROR_CONNECTION);
            case NETWORK:
                return AgentI18n.get(locale, AgentI18nKeys.REACT_REASON_ERROR_NETWORK);
            default:
                return AgentI18n.get(locale, AgentI18nKeys.REACT_REASON_ERROR_OTHER);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> T findCause(Throwable e, Class<T> clazz) {
        Throwable cause = e;
        while (cause != null) {
            if (clazz.isInstance(cause)) {
                return (T) cause;
            }
            cause = cause.getCause();
        }
        return null;
    }

    /**
     * 移除技术性标签（如 <think>）及协议引导词（如 Thought:），获取纯净思考主体
     */
    private String extractThought(ReActTrace trace, String clearContent) {
        if (Utils.isEmpty(clearContent)) {
            return "";
        }

        if (trace.getConfig().getStyle() == ReActStyle.NATIVE_TOOL) {
            return clearContent;
        }

        String result;
        int labelIndex = clearContent.indexOf(THOUGHT_LABEL);
        if(labelIndex < 0){
            return "";
        }

        result = clearContent.substring(labelIndex + THOUGHT_LABEL.length()).trim();

        labelIndex = result.indexOf("\nAction:");
        if (labelIndex > -1) {
            result = result.substring(0, labelIndex).trim();
        }

        return result;
    }

    /**
     * 清理推理过程，从思考片段中提取最终业务答案
     */
    private String extractFinalAnswer(String clearContent) {
        if (Utils.isEmpty(clearContent)) {
            return "";
        }

        String answer = clearContent;
        String marker = config.getFinishMarker();

        int markerIndex = answer.indexOf(marker);
        if (markerIndex < 0) {
            /**
             * 示例："\n\nThought: 用户想要转账500元给老张，但是缺少必需的收款人银行卡号信息，需要向用户询问。\nAction: 我需要向用户询问老张的银行卡号，因为这是执行转账操作的必需参数。"
             * */
            marker = "Action:";
            markerIndex = answer.indexOf(marker);
        }

        if (markerIndex < 0) {
            return "";
        }

        answer = answer.substring(markerIndex + marker.length()).trim();
        return answer;
    }

    private static final String THOUGHT_LABEL = "Thought:";
}