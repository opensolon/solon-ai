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
package features.ai.react.task;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.agent.Agent;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.react.*;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.react.task.ReasonTask;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.ChatRequestDesc;
import org.noear.solon.ai.chat.ChatResponse;
import org.noear.solon.ai.chat.event.ChatEvent;
import org.noear.solon.ai.chat.event.ChatEventDefault;
import org.noear.solon.ai.chat.event.ChatEventType;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.prompt.PromptImpl;
import org.noear.solon.flow.FlowContext;
import org.noear.solon.net.http.HttpResponseException;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.*;

import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * ReasonTask 单元测试
 *
 * <p>覆盖核心的容错处理逻辑：模型响应内容及工具调用均为空时，
 * 引导其重新生成的机制（格式修正 / 自我反思），包括重试计数、边界条件恢复等。</p>
 */
public class ReasonTaskTest {

    private ReasonTask reasonTask;
    private ReActTrace trace;
    private ReActAgentConfig config;
    private ReActAgent agent;
    private FlowContext context;
    private Prompt workingMemory;
    private ChatModel chatModel;
    private ChatRequestDesc reqDesc;
    private AtomicInteger emptyRetryCounter;
    private AgentSession session;

    @BeforeEach
    public void setUp() throws Exception {
        config = mock(ReActAgentConfig.class);
        agent = mock(ReActAgent.class);
        trace = mock(ReActTrace.class);
        context = mock(FlowContext.class);
        workingMemory = new PromptImpl();
        chatModel = mock(ChatModel.class);
        reqDesc = mock(ChatRequestDesc.class);
        emptyRetryCounter = new AtomicInteger(0);
        session = mock(AgentSession.class);

        reasonTask = new ReasonTask(config, agent);

        // === ReActTrace ===
        when(trace.getRoute()).thenReturn("reason");
        when(trace.nextTurn()).thenReturn(1);
        when(trace.getWorkingMemory()).thenReturn(workingMemory);
        when(trace.getEmptyRetryCounter()).thenReturn(emptyRetryCounter);
        when(trace.getAgentName()).thenReturn("TestAgent");
        when(trace.getSession()).thenReturn(session);
        when(session.isPending()).thenReturn(false);
        when(trace.hasPlans()).thenReturn(false);
        when(trace.getProtocol()).thenReturn(null);
        when(trace.getLastReasonMessage()).thenReturn(null);
        when(trace.getConfig()).thenReturn(config);  // ← 关键：之前遗漏了

        // === ReActOptions（真实实例：ReasonTask 需要其真实字段；提示词走子类覆盖） ===
        ReActOptions options = newTestOptions();
        when(trace.getOptions()).thenReturn(options);

        // === ReActAgentConfig ===
        when(config.getName()).thenReturn("TestAgent");
        when(config.getStyle()).thenReturn(ReActStyle.STRUCTURED_TEXT);
        when(config.getFinishMarker()).thenReturn("[TEST_FINISH]");

        // === ChatModel chain（使 callWithRetry 可顺利执行） ===
        when(chatModel.prompt(anyList())).thenReturn(reqDesc);
        when(reqDesc.options(any(Consumer.class))).thenReturn(reqDesc);
    }

    // ==================== 辅助方法 ====================

    /**
     * 构造测试用 ReActOptions
     *
     * <p>必须是真实实例（ReasonTask 会读 maxTurns / chatModel / toolContext 等真实字段），
     * 只把提示词与语言固定为可校验值；注意不能对真实对象使用 when(...) 打桩。</p>
     */
    private ReActOptions newTestOptions() {
        return new ReActOptions(chatModel) {
            @Override
            public String getSystemPromptFor(ReActTrace trace, FlowContext ctx) {
                return "System prompt";
            }

            @Override
            public Locale getLocale() {
                return Locale.CHINESE;
            }
        };
    }

    /**
     * 构造一个 mock ChatResponse（便于控制 message 行为）
     */
    private ChatResponse mockResponse(AssistantMessage message) {
        ChatResponse resp = mock(ChatResponse.class);
        when(resp.isEmpty()).thenReturn(false);
        when(resp.getMessage()).thenReturn(message);
        when(resp.getToolCalls()).thenReturn(message.getToolCalls() == null ? java.util.Collections.emptyList() : message.getToolCalls());
        when(resp.getUsage()).thenReturn(null);
        return resp;
    }

    /**
     * 通过 JSON 构造 AssistantMessage
     */
    private AssistantMessage msgFromJson(String json) {
        return (AssistantMessage) ChatMessage.fromJson(json);
    }

    @Test
    @DisplayName("连续 PTL 会逐次压缩并重建请求")
    public void testRepeatedContextLengthExceeded_compressesAgain() throws Throwable {
        org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor compression =
                new org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor(10, 0.75D, null);
        ReActOptions options = newTestOptions();
        options.getModelOptions().interceptorAdd(compression);
        when(trace.getOptions()).thenReturn(options);

        ChatRequestDesc first = mock(ChatRequestDesc.class);
        ChatRequestDesc second = mock(ChatRequestDesc.class);
        ChatRequestDesc third = mock(ChatRequestDesc.class);
        when(first.options(any(Consumer.class))).thenReturn(first);
        when(second.options(any(Consumer.class))).thenReturn(second);
        when(third.options(any(Consumer.class))).thenReturn(third);
        when(first.call()).thenThrow(new RuntimeException("context_length_exceeded"));
        when(second.call()).thenThrow(new RuntimeException("context_length_exceeded"));
        ChatResponse success = mockResponse(msgFromJson("{\"role\":\"assistant\",\"content\":\"done\"}"));
        when(third.call()).thenReturn(success);

        List<List<ChatMessage>> snapshots = new ArrayList<>();
        when(chatModel.prompt(anyList())).thenAnswer(invocation -> {
            snapshots.add(new ArrayList<>(invocation.getArgument(0)));
            if (snapshots.size() == 1) return first;
            if (snapshots.size() == 2) return second;
            return third;
        });

        workingMemory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        for (int i = 0; i < 30; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("history-" + i));
        }

        reasonTask.run(trace, context);

        assertEquals(3, snapshots.size());
        assertTrue(snapshots.get(1).size() < snapshots.get(0).size());
        assertTrue(snapshots.get(2).size() <= snapshots.get(1).size());
    }

    @Test
    @DisplayName("重试拦截器异常不会覆盖原始请求并允许后续重试")
    public void testReasonRetryInterceptorFailureIsIsolated() throws Throwable {
        ReActInterceptor broken = new ReActInterceptor() {
            @Override
            public boolean onReasonRetry(ReActTrace trace, Throwable error, int attempt, String systemPrompt) {
                throw new IllegalStateException("interceptor failed");
            }
        };
        ReActOptions options = newTestOptions();
        options.getModelOptions().interceptorAdd(broken);
        when(trace.getOptions()).thenReturn(options);

        ChatResponse success = mockResponse(msgFromJson("{\"role\":\"assistant\",\"content\":\"done\"}"));
        when(reqDesc.call()).thenThrow(new RuntimeException("temporary failure")).thenReturn(success);

        reasonTask.run(trace, context);

        verify(reqDesc, times(2)).call();
    }

    private HttpResponseException badRequest(String body) {
        HttpResponseException error = mock(HttpResponseException.class);
        when(error.code()).thenReturn(400);
        when(error.getMessage()).thenReturn("400 Bad Request from POST /v1/responses");
        when(error.bodyBytes()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        return error;
    }

    @Test
    public void streamingHttp400RebuildsOnlyAfterContextCompression() throws Throwable {
        when(trace.hasStreamSink()).thenReturn(true);
        trace.getOptions().getModelOptions().interceptorAdd(new ContextCompressionInterceptor(100000, 0.8D, null));
        workingMemory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        for (int i = 0; i < 30; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("history-" + i));
        }
        List<Integer> sizes = new ArrayList<>();
        when(chatModel.prompt(anyList())).thenAnswer(invocation -> {
            sizes.add(((List<?>) invocation.getArgument(0)).size());
            return reqDesc;
        });
        ChatResponse done = mockResponse(ChatMessage.ofAssistant("done"));
        HttpResponseException error = badRequest("{\"error\":{\"code\":\"context_length_exceeded\"}}");
        when(reqDesc.stream()).thenReturn(Flux.error(error))
                .thenReturn(Flux.just(ChatEventDefault.of(ChatEventType.RESPONSE_END).response(done).build()));
        reasonTask.run(trace, context);
        assertEquals(2, sizes.size());
        assertTrue(sizes.get(1) < sizes.get(0));
    }

    @Test
    public void http400WithoutContextRebuildIsNotReplayed() throws Throwable {
        when(trace.hasStreamSink()).thenReturn(true);
        HttpResponseException error = badRequest("{\"error\":{\"code\":\"context_length_exceeded\"}}");
        when(reqDesc.stream()).thenReturn(Flux.error(error));
        reasonTask.run(trace, context);
        verify(reqDesc).stream();
    }

    @Test
    public void unrelatedHttp400DoesNotTriggerCompression() throws Throwable {
        when(trace.hasStreamSink()).thenReturn(true);
        ReActInterceptor hook = mock(ReActInterceptor.class);
        when(hook.isEnabled()).thenReturn(true);
        trace.getOptions().getModelOptions().interceptorAdd(hook);
        HttpResponseException error = badRequest("{\"error\":{\"code\":\"invalid_request_error\",\"message\":\"model paused\"}}");
        when(reqDesc.stream()).thenReturn(Flux.error(error));
        reasonTask.run(trace, context);
        verify(reqDesc).stream();
        verify(hook, never()).onReasonRetry(any(), any(), anyInt(), any());
    }

    @Test
    public void contextErrorAfterVisibleOutputDoesNotReplay() throws Throwable {
        when(trace.hasStreamSink()).thenReturn(true);
        ChatEvent text = ChatEventDefault.of(ChatEventType.TEXT_DELTA).text("partial").build();
        HttpResponseException error = badRequest("{\"error\":{\"code\":\"context_length_exceeded\"}}");
        when(reqDesc.stream()).thenReturn(Flux.just(text).concatWith(Flux.error(error)));
        reasonTask.run(trace, context);
        verify(reqDesc).stream();
    }

    @Test
    @DisplayName("context_length_exceeded 后压缩并基于新消息重建请求")
    public void testContextLengthExceeded_compressesAndRebuildsRequest() throws Throwable {
        org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor compression =
                new org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor(10, 0.75D, null);
        ReActOptions options = newTestOptions();
        options.getModelOptions().interceptorAdd(compression);
        when(trace.getOptions()).thenReturn(options);

        ChatRequestDesc first = mock(ChatRequestDesc.class);
        ChatRequestDesc second = mock(ChatRequestDesc.class);
        when(first.options(any(Consumer.class))).thenReturn(first);
        when(second.options(any(Consumer.class))).thenReturn(second);
        when(first.call()).thenThrow(new RuntimeException("context_length_exceeded"));
        ChatResponse success = mockResponse(msgFromJson("{\"role\":\"assistant\",\"content\":\"done\"}"));
        when(second.call()).thenReturn(success);

        List<List<ChatMessage>> snapshots = new ArrayList<>();
        when(chatModel.prompt(anyList())).thenAnswer(invocation -> {
            List<ChatMessage> input = invocation.getArgument(0);
            snapshots.add(new ArrayList<>(input));
            return snapshots.size() == 1 ? first : second;
        });

        workingMemory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        for (int i = 0; i < 12; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("history-" + i));
        }

        reasonTask.run(trace, context);

        assertEquals(2, snapshots.size());
        assertTrue(snapshots.get(1).size() < snapshots.get(0).size());
        verify(first).call();
        verify(second).call();
    }


    @Test
    @DisplayName("计划看板作为瞬时尾部消息发送且不污染系统提示与工作记忆")
    public void testPlanContextIsTransientTailMessage() throws Throwable {
        ReActOptions options = spy(newTestOptions());
        doReturn(true).when(options).isPlanningMode();
        when(trace.getOptions()).thenReturn(options);
        when(trace.hasPlans()).thenReturn(true);
        when(trace.getPlans()).thenReturn(Arrays.asList("收集资料", "形成结论"));
        when(trace.getPlanIndex()).thenReturn(0);

        List<List<ChatMessage>> snapshots = new ArrayList<>();
        when(chatModel.prompt(anyList())).thenAnswer(invocation -> {
            snapshots.add(new ArrayList<>(invocation.getArgument(0)));
            return reqDesc;
        });
        ChatResponse success = mockResponse(
                msgFromJson("{\"role\":\"assistant\",\"content\":\"done\"}"));
        when(reqDesc.call()).thenReturn(success);

        reasonTask.run(trace, context);

        assertEquals(1, snapshots.size());
        List<ChatMessage> requestMessages = snapshots.get(0);
        assertEquals("System prompt", requestMessages.get(0).getContent());
        assertFalse(requestMessages.get(0).getContent().contains("执行计划进度看板"));
        assertTrue(requestMessages.get(requestMessages.size() - 1).getContent().contains("[执行计划进度看板]"));
        assertTrue(requestMessages.get(requestMessages.size() - 1).getContent().contains("1. [●] 收集资料"));
        assertTrue(workingMemory.getMessages().isEmpty(), "瞬时计划看板不应写入 WorkingMemory");
    }

    @Test
    @DisplayName("物理重试时重新渲染被拦截器修改后的计划看板")
    public void testPlanContextRebuiltAfterRetry() throws Throwable {
        AtomicInteger planIndex = new AtomicInteger(0);
        ReActInterceptor planUpdater = new ReActInterceptor() {
            @Override
            public boolean onReasonRetry(ReActTrace trace, Throwable error, int attempt, String systemPrompt) {
                planIndex.set(1);
                return true;
            }
        };
        ReActOptions options = spy(newTestOptions());
        doReturn(true).when(options).isPlanningMode();
        options.getModelOptions().interceptorAdd(planUpdater);
        when(trace.getOptions()).thenReturn(options);
        when(trace.hasPlans()).thenReturn(true);
        when(trace.getPlans()).thenReturn(Arrays.asList("第一步", "第二步"));
        when(trace.getPlanIndex()).thenAnswer(invocation -> planIndex.get());

        ChatRequestDesc first = mock(ChatRequestDesc.class);
        ChatRequestDesc second = mock(ChatRequestDesc.class);
        when(first.options(any(Consumer.class))).thenReturn(first);
        when(second.options(any(Consumer.class))).thenReturn(second);
        when(first.call()).thenThrow(new RuntimeException("temporary failure"));
        ChatResponse success = mockResponse(
                msgFromJson("{\"role\":\"assistant\",\"content\":\"done\"}"));
        when(second.call()).thenReturn(success);

        List<List<ChatMessage>> snapshots = new ArrayList<>();
        when(chatModel.prompt(anyList())).thenAnswer(invocation -> {
            snapshots.add(new ArrayList<>(invocation.getArgument(0)));
            return snapshots.size() == 1 ? first : second;
        });

        reasonTask.run(trace, context);

        assertEquals(2, snapshots.size());
        String firstContext = snapshots.get(0).get(snapshots.get(0).size() - 1).getContent();
        String secondContext = snapshots.get(1).get(snapshots.get(1).size() - 1).getContent();
        assertTrue(firstContext.contains("1. [●] 第一步"));
        assertTrue(secondContext.contains("1. [√] 第一步"));
        assertTrue(secondContext.contains("2. [●] 第二步"));
        assertFalse(secondContext.contains("Human-In-The-Loop Context"));
    }

    @Test
    @DisplayName("正常响应（有结果内容）：重置空响应计数器为 0")
    public void testNormalResponse_withResultContent() throws Throwable {
        // getResultContent() 返回非空内容
        AssistantMessage msg = msgFromJson("{\"role\":\"assistant\",\"content\":\"Here is the final answer.\"}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        emptyRetryCounter.set(2);
        reasonTask.run(trace, context);

        assertEquals(0, emptyRetryCounter.get(), "正常响应后计数器应重置为 0");
    }

    @Test
    @DisplayName("正常响应（有工具调用）：重置空响应计数器为 0")
    public void testNormalResponse_withToolCalls() throws Throwable {
        // 工具调用优先级高于 resultContent
        AssistantMessage msg = msgFromJson("{" +
                "  \"role\": \"assistant\"," +
                "  \"toolCalls\": [{\"id\":\"1\",\"name\":\"search\",\"arguments\":{}}]" +
                "}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        emptyRetryCounter.set(5);
        reasonTask.run(trace, context);

        assertEquals(0, emptyRetryCounter.get(), "有工具调用时计数器应重置");
    }

    @Test
    @DisplayName("正常响应之后 route 不被设为 ID_REASON")
    public void testNormalResponse_routeNotSetToReason() throws Throwable {
        AssistantMessage msg = msgFromJson("{\"role\":\"assistant\",\"content\":\"Final answer.\"}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        reasonTask.run(trace, context);

        verify(trace, never()).setRoute(ReActAgent.ID_REASON);
    }

    // ==================== 空响应 + 有思考内容（格式修正） ====================
    //
    // 「有思考内容」= 独立 thinking 字段或旧 content 内嵌 <think>，正文投影为空时走格式修正分支

    @Test
    @DisplayName("空响应但有思考内容（第 1 次）：注入格式修正提示，设置 route=reason")
    public void testEmptyResponse_withContent_retry1() throws Throwable {
        // content 有 <think> 且 </think> 后无内容 → getResultContent()="", getContent() 非空
        AssistantMessage msg = msgFromJson("{\"role\":\"assistant\",\"content\":\"<think>I need to analyze</think>\"}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        reasonTask.run(trace, context);

        assertEquals(1, emptyRetryCounter.get());

        List<ChatMessage> msgs = workingMemory.getMessages();
        assertEquals(2, msgs.size(), "应注入 2 条消息（原始思考 + 格式修正提示）");
        assertTrue(msgs.get(0) instanceof AssistantMessage, "第 1 条应为 AssistantMessage");
        assertTrue(msgs.get(1).getContent().contains("输出格式修正 (Format Correction)"),
                "应为格式修正提示");
        assertTrue(msgs.get(1).getContent().contains("第 1 次尝试"),
                "应包含第 1 次尝试的计数");

        verify(trace).setRoute(ReActAgent.ID_REASON);
    }

    @Test
    @DisplayName("空响应但有思考内容（第 2 次）：再次注入格式修正提示")
    public void testEmptyResponse_withContent_retry2() throws Throwable {
        AssistantMessage msg = msgFromJson("{\"role\":\"assistant\",\"content\":\"<think>More analysis</think>\"}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        emptyRetryCounter.set(1);
        reasonTask.run(trace, context);

        assertEquals(2, emptyRetryCounter.get());

        List<ChatMessage> msgs = workingMemory.getMessages();
        assertEquals(2, msgs.size());
        assertTrue(msgs.get(1).getContent().contains("输出格式修正 (Format Correction)"));
        assertTrue(msgs.get(1).getContent().contains("第 2 次尝试"));

        verify(trace).setRoute(ReActAgent.ID_REASON);
    }

    @Test
    @DisplayName("独立 thinking 字段：保留思考上下文并注入格式修正提示")
    public void testEmptyResponse_withThinkingField_retry() throws Throwable {
        AssistantMessage msg = new AssistantMessage("", "field thinking");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        reasonTask.run(trace, context);

        assertEquals(1, emptyRetryCounter.get());
        assertEquals(2, workingMemory.getMessages().size());
        AssistantMessage preserved = (AssistantMessage) workingMemory.getMessages().get(0);
        assertEquals("field thinking", preserved.getThinking());
        assertTrue(workingMemory.getMessages().get(1).getContent().contains("输出格式修正"));
        verify(trace).setRoute(ReActAgent.ID_REASON);
    }

    @Test
    @DisplayName("空响应只有 <think> 无 </think>：同样作为思考上下文走格式修正")
    public void testEmptyResponse_withUnclosedThink() throws Throwable {
        // <think> 未闭合 → 正文为空，但仍可恢复 thinking 并保留到重试上下文
        AssistantMessage msg = msgFromJson("{\"role\":\"assistant\",\"content\":\"<think>incomplete\"}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        reasonTask.run(trace, context);

        assertEquals(1, emptyRetryCounter.get());
        List<ChatMessage> msgs = workingMemory.getMessages();
        assertEquals(2, msgs.size());
        assertTrue(msgs.get(1).getContent().contains("输出格式修正 (Format Correction)"));
    }

    // ==================== 空响应 + 无任何内容（自我反思） ====================
    //
    // 「无任何内容」= content 为 null（JSON 中无 content 字段）
    //   → getContent()=null, getResultContent()="" → 走自我反思分支

    @Test
    @DisplayName("空响应且无任何内容（第 1 次）：注入自我反思提示")
    public void testEmptyResponse_withoutContent_retry1() throws Throwable {
        AssistantMessage msg = msgFromJson("{\"role\":\"assistant\"}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        reasonTask.run(trace, context);

        assertEquals(1, emptyRetryCounter.get());

        List<ChatMessage> msgs = workingMemory.getMessages();
        assertEquals(1, msgs.size(), "应注入 1 条自我反思提示");
        assertTrue(msgs.get(0).getContent().contains("自我反思 (Self-Reflection)"));
        assertTrue(msgs.get(0).getContent().contains("第 1 次尝试"));

        verify(trace).setRoute(ReActAgent.ID_REASON);
    }

    @Test
    @DisplayName("空响应且无任何内容（第 2 次）：再次注入自我反思提示")
    public void testEmptyResponse_withoutContent_retry2() throws Throwable {
        AssistantMessage msg = msgFromJson("{\"role\":\"assistant\"}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        emptyRetryCounter.set(1);
        reasonTask.run(trace, context);

        assertEquals(2, emptyRetryCounter.get());

        List<ChatMessage> msgs = workingMemory.getMessages();
        assertEquals(1, msgs.size());
        assertTrue(msgs.get(0).getContent().contains("自我反思 (Self-Reflection)"));

        verify(trace).setRoute(ReActAgent.ID_REASON);
    }

    // ==================== 空响应 + 重试耗尽 ====================

    @Test
    @DisplayName("空响应（有内容）达到重试上限：不再注入提示，软上限变硬直接 END")
    public void testEmptyResponse_withContent_retriesExhausted() throws Throwable {
        AssistantMessage msg = msgFromJson("{\"role\":\"assistant\",\"content\":\"<think>Still thinking</think>\"}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        emptyRetryCounter.set(2);
        reasonTask.run(trace, context);

        assertEquals(3, emptyRetryCounter.get());

        // 不应注入任何新提示消息
        assertTrue(workingMemory.getMessages().isEmpty(),
                "重试耗尽后不应注入任何提示消息");
        // 软上限变硬：不再保持 REASON 空转，而是直接 END + 兑底 FinalAnswer
        verify(trace).setRoute(Agent.ID_END);
        verify(trace, never()).setRoute(ReActAgent.ID_REASON);
        // 纯思考轮降级用思考内容作答：属正常收口（abnormal=false），不走单参兜底文案
        verify(trace).setFinalAnswer(eq("Still thinking"), eq(false));
        verify(trace, never()).setFinalAnswer(anyString());
    }

    @Test
    @DisplayName("独立 thinking 字段达到重试上限：降级为正常最终答案")
    public void testEmptyResponse_withThinkingField_retriesExhausted() throws Throwable {
        AssistantMessage msg = new AssistantMessage("", "Field fallback");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);
        emptyRetryCounter.set(2);

        reasonTask.run(trace, context);

        verify(trace).setRoute(Agent.ID_END);
        verify(trace).setFinalAnswer("Field fallback", false);
    }

    @Test
    @DisplayName("空响应（无内容）达到重试上限：软上限变硬直接 END")
    public void testEmptyResponse_withoutContent_retriesExhausted() throws Throwable {
        AssistantMessage msg = msgFromJson("{\"role\":\"assistant\"}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        emptyRetryCounter.set(2);
        reasonTask.run(trace, context);

        assertEquals(3, emptyRetryCounter.get());
        assertTrue(workingMemory.getMessages().isEmpty(),
                "重试耗尽后不应注入任何提示消息");
        verify(trace).setRoute(Agent.ID_END);
        verify(trace, never()).setRoute(ReActAgent.ID_REASON);
        verify(trace).setFinalAnswer(anyString());
    }

    // ==================== 计数器恢复 ====================

    @Test
    @DisplayName("先空后正常：计数器从累加状态正确恢复为 0")
    public void testCounterResetAfterSuccessfulResponse() throws Throwable {
        // 第 1 次：空响应
        AssistantMessage emptyMsg = msgFromJson("{\"role\":\"assistant\",\"content\":\"<think>thinking</think>\"}");
        ChatResponse emptyResp = mockResponse(emptyMsg);
        when(reqDesc.call()).thenReturn(emptyResp);
        reasonTask.run(trace, context);
        assertEquals(1, emptyRetryCounter.get());

        // 第 2 次：空响应
        reasonTask.run(trace, context);
        assertEquals(2, emptyRetryCounter.get());

        // 第 3 次：正常响应 → 计数器重置
        AssistantMessage normalMsg = msgFromJson("{\"role\":\"assistant\",\"content\":\"Final answer.\"}");
        ChatResponse normalResp = mockResponse(normalMsg);
        when(reqDesc.call()).thenReturn(normalResp);

        reasonTask.run(trace, context);

        assertEquals(0, emptyRetryCounter.get(),
                "正常响应后空响应计数器应恢复为 0");
    }

    // ==================== 边界场景 ====================

    @Test
    @DisplayName("有工具调用（无 resultContent）：不算空响应")
    public void testToolCallsOnly_notEmpty() throws Throwable {
        AssistantMessage msg = msgFromJson("{" +
                "  \"role\": \"assistant\"," +
                "  \"toolCalls\": [{\"id\":\"1\",\"name\":\"search\",\"arguments\":{}}]" +
                "}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        emptyRetryCounter.set(3);
        reasonTask.run(trace, context);

        assertEquals(0, emptyRetryCounter.get(),
                "有工具调用时计数器应重置");
    }

    @Test
    @DisplayName("有结果内容（无 toolCalls）：不算空响应")
    public void testResultContentNotEmpty_notEmpty() throws Throwable {
        AssistantMessage msg = msgFromJson("{\"role\":\"assistant\",\"content\":\"Final answer.\"}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        emptyRetryCounter.set(1);
        reasonTask.run(trace, context);

        assertEquals(0, emptyRetryCounter.get(),
                "有结果内容时计数器应重置");
    }

    @Test
    @DisplayName("仅有媒体（无文本/无 toolCalls）：不算空响应，不注入自我反思")
    public void testMediaOnly_notEmpty() throws Throwable {
        AssistantMessage msg = ChatMessage.ofAssistant(
                "",
                org.noear.solon.ai.chat.content.ImageBlock.ofUrl("https://example.com/gen.png"));
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        emptyRetryCounter.set(2);
        reasonTask.run(trace, context);

        assertEquals(0, emptyRetryCounter.get(), "media-only 响应应重置空响应计数器");
        assertTrue(workingMemory.getMessages().isEmpty(), "不应注入格式修正/自我反思提示");
        verify(trace, never()).setRoute(ReActAgent.ID_REASON);
    }

    @Test
    @DisplayName("NATIVE_TOOL 风格 media-only：路由到 END")
    public void testMediaOnly_nativeTool_routesToEnd() throws Throwable {
        when(config.getStyle()).thenReturn(ReActStyle.NATIVE_TOOL);

        AssistantMessage msg = ChatMessage.ofAssistant(
                "",
                org.noear.solon.ai.chat.content.ImageBlock.ofUrl("https://example.com/gen2.png"));
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        reasonTask.run(trace, context);

        assertEquals(0, emptyRetryCounter.get());
        verify(trace).setFinalMediaBlocks(anyList());
        verify(trace).setRoute(Agent.ID_END);
        verify(trace).setFinalAnswer(anyString(), eq(false));
    }

    @Test
    @DisplayName("响应为 null 提前返回，不触发空响应逻辑")
    public void testNullResponse_earlyReturn() throws Throwable {
        when(reqDesc.call()).thenThrow(new RuntimeException("模拟失败"));

        emptyRetryCounter.set(1);
        reasonTask.run(trace, context);

        // callWithRetry 异常 → handleLastException 返回 null → setRoute(Agent.ID_END) 在 handleLastException 中调用一次
        assertEquals(1, emptyRetryCounter.get(),
                "null 响应应提前返回，不修改计数器");
        verify(trace, atLeastOnce()).setRoute(Agent.ID_END);
    }

    @Test
    @DisplayName("Session 挂起时提前返回，且不注入含错误审批语义的 HITL 消息")
    public void testSessionPending_earlyReturn() throws Throwable {
        AssistantMessage msg = msgFromJson("{\"role\":\"assistant\"}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);
        when(session.isPending()).thenReturn(true);

        List<List<ChatMessage>> snapshots = new ArrayList<>();
        when(chatModel.prompt(anyList())).thenAnswer(invocation -> {
            snapshots.add(new ArrayList<>(invocation.getArgument(0)));
            return reqDesc;
        });

        emptyRetryCounter.set(1);
        reasonTask.run(trace, context);

        assertEquals(1, emptyRetryCounter.get(),
                "session 挂起应提前返回，不修改计数器");
        assertEquals(1, snapshots.size());
        assertEquals(1, snapshots.get(0).size(), "无计划时不应额外注入瞬时消息");
        assertFalse(snapshots.get(0).get(0).getContent().contains("Human-In-The-Loop Context"));
    }

    // ==================== 提示内容验证 ====================

    @Test
    @DisplayName("格式修正提示包含正确的轮次和重试序号")
    public void testFormatFixPrompt_content() throws Throwable {
        AssistantMessage msg = msgFromJson("{\"role\":\"assistant\",\"content\":\"<think>Let me think</think>\"}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        when(trace.nextTurn()).thenReturn(5);

        reasonTask.run(trace, context);

        List<ChatMessage> msgs = workingMemory.getMessages();
        assertEquals(2, msgs.size());

        String promptContent = msgs.get(1).getContent();
        assertAll("格式修正提示内容验证",
                () -> assertTrue(promptContent.contains("第 5 轮"), "应包含轮次"),
                () -> assertTrue(promptContent.contains("第 1 次尝试"), "应包含重试次数"),
                () -> assertTrue(promptContent.contains("未包含有效的行动"), "应指出缺少行动"),
                () -> assertTrue(promptContent.contains("Final Answer"), "应提及 Final Answer")
        );
    }

    @Test
    @DisplayName("自我反思提示包含正确的轮次和重试序号")
    public void testReflectPrompt_content() throws Throwable {
        AssistantMessage msg = msgFromJson("{\"role\":\"assistant\"}");
        ChatResponse resp = mockResponse(msg);
        when(reqDesc.call()).thenReturn(resp);

        when(trace.nextTurn()).thenReturn(3);
        emptyRetryCounter.set(1);

        reasonTask.run(trace, context);

        List<ChatMessage> msgs = workingMemory.getMessages();
        assertEquals(1, msgs.size());

        String promptContent = msgs.get(0).getContent();
        assertAll("自我反思提示内容验证",
                () -> assertTrue(promptContent.contains("第 3 轮"), "应包含轮次"),
                () -> assertTrue(promptContent.contains("第 2 次尝试"), "应包含重试次数"),
                () -> assertTrue(promptContent.contains("回溯任务目标"), "应包含回溯任务目标"),
                () -> assertTrue(promptContent.contains("审视历史轨迹"), "应包含审视历史轨迹"),
                () -> assertTrue(promptContent.contains("策略修正"), "应包含策略修正")
        );
    }
}
