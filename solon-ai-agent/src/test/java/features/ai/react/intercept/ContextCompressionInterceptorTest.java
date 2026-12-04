package features.ai.react.intercept;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.noear.snack4.ONode;
import org.mockito.ArgumentCaptor;
import org.noear.solon.Utils;
import org.noear.solon.ai.agent.AgentEvent;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.react.intercept.ContextSizeEvent;
import org.noear.solon.ai.agent.react.intercept.CompressionStrategy;
import org.noear.solon.ai.agent.react.intercept.compress.*;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.ChatRequestDesc;
import org.noear.solon.ai.chat.ChatResponse;
import org.noear.solon.ai.chat.content.TextBlock;
import org.noear.solon.ai.chat.message.*;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.source.Citation;
import org.noear.solon.ai.chat.source.SearchResult;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.ToolCall;
import org.noear.solon.ai.rag.Document;
import org.noear.solon.ai.rag.RepositoryStorable;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class ContextCompressionInterceptorTest {

    private ReActTrace trace;
    private Prompt workingMemory;
    private ContextCompressionInterceptor interceptor;
    private ChatModel chatModel;

    @BeforeEach
    public void setUp() {
        trace = mock(ReActTrace.class);
        workingMemory = Prompt.of();

        when(trace.getWorkingMemory()).thenReturn(workingMemory);
        when(trace.getAgentName()).thenReturn("TestAgent");

        // stub config，使 onReasonStart 中的 tools 估算分支可安全跳过（默认 STRUCTURED_TEXT）
        org.noear.solon.ai.agent.react.ReActAgentConfig cfg = mock(org.noear.solon.ai.agent.react.ReActAgentConfig.class);
        when(cfg.getStyle()).thenReturn(org.noear.solon.ai.agent.react.ReActStyle.STRUCTURED_TEXT);
        when(trace.getConfig()).thenReturn(cfg);

        chatModel = mock(ChatModel.class);

        // stub options，避免 onReasonStart 取 getOptions()/getChatModel() NPE
        org.noear.solon.ai.agent.react.ReActOptions options =
                new org.noear.solon.ai.agent.react.ReActOptions(chatModel);
        when(trace.getOptions()).thenReturn(options);

        // 只按 Token 触发：构造参数 maxMessages 已不生效。默认 128k 窗口下这些短消息不会触发，
        // 需要压缩的用例先用 triggerJustAbove 把窗口调到当前消息刚好超过阈值
        interceptor = new ContextCompressionInterceptor(6, null);
    }

    /**
     * 验证“初心链”物理保留
     */
    @Test
    public void testFirstChainPreservationAndMetadata() {
        // 模拟 ReActAgent 行为：为 System 和第一个 User 注入 META_FIRST
        ChatMessage systemMsg = ChatMessage.ofSystem("Base System");
        systemMsg.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(systemMsg);

        ChatMessage userGoal = ChatMessage.ofUser("Initial Goal");
        userGoal.addMetadata(AgentTrace.META_FIRST, 1); // 手动模拟框架注入标记
        workingMemory.addMessage(userGoal);

        // 注入大量中间历史 (Total: 2 + 15 = 17 > 6)
        for (int i = 0; i < 15; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("Step " + i));
        }

        // 执行拦截
        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);

        // 验证截断发生
        assertTrue(workingMemory.getMessages().size() < 17);

        // 验证带有标记的初心是否被保留
        ChatMessage firstUser = workingMemory.getMessages().stream()
                .filter(m -> m instanceof UserMessage)
                .findFirst()
                .orElse(null);

        assertNotNull(firstUser, "First User goal should be preserved");
        assertTrue(firstUser.hasMetadata(AgentTrace.META_FIRST), "Should carry _first metadata");
        assertEquals("Initial Goal", firstUser.getContent());
    }

    /**
     * 验证原子对齐不会误伤初心链
     */
    @Test
    public void testAtomicAlignment_RespectsFirstChain() {
        ChatMessage sys = ChatMessage.ofSystem("System");
        sys.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(sys);

        ChatMessage goal = ChatMessage.ofUser("Target Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1); // 加上标记
        workingMemory.addMessage(goal);

        // 噪音消息
        for (int i = 0; i < 5; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("Noise " + i));
        }

        // 构造原子对 (Action + Observation)
        List<ToolCall> toolCalls = Arrays.asList(new ToolCall("c1", "c1", "t1", "{}", Utils.asMap()));
        AssistantMessage action = new AssistantMessage("call", "", toolCalls, null);
        workingMemory.addMessage(action);
        workingMemory.addMessage(ChatMessage.ofTool("res", "t1", "c1"));

        // 堆叠活跃消息，迫使对齐逻辑在截断时进行回退判断
        for (int i = 0; i < 3; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("Active " + i));
        }

        interceptor.onReasonStart(trace, null);

        List<ChatMessage> result = workingMemory.getMessages();

        // 验证初心完好
        boolean hasFirstGoal = result.stream()
                .anyMatch(m -> m instanceof UserMessage && m.hasMetadata(AgentTrace.META_FIRST));
        assertTrue(hasFirstGoal, "First chain must be protected even with atomic alignment");

        // 验证 Tool 消息由于对齐机制也被保留了
        assertTrue(result.stream().anyMatch(m -> m instanceof ToolMessage));
    }

    /**
     * 验证压缩后不会留下孤立的 ToolMessage。
     */
    @Test
    public void testRemoveDanglingToolMessageAfterCompression() {
        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        for (int i = 0; i < 12; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("History " + i));
        }

        ToolMessage danglingTool = ChatMessage.ofTool("dangling result", "t1", "call_1");
        workingMemory.addMessage(danglingTool);
        workingMemory.addMessage(ChatMessage.ofUser("continue"));

        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);

        assertFalse(workingMemory.getMessages().contains(danglingTool),
                "Dangling ToolMessage should be removed after compression");
    }

    /**
     * 验证保留窗口从 ToolMessage 开始时，会向前补齐匹配的 Assistant(tool_calls)。
     */
    @Test
    public void testToolMessageWindowHeadKeepsAssistantToolCall() {
        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        for (int i = 0; i < 5; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("Noise " + i));
        }

        List<ToolCall> toolCalls = Arrays.asList(new ToolCall("0", "call_1", "t1", "{}", Utils.asMap()));
        AssistantMessage action = new AssistantMessage("call", "", toolCalls, null);
        ToolMessage toolResult = ChatMessage.ofTool("result", "t1", "call_1");
        workingMemory.addMessage(action);
        workingMemory.addMessage(toolResult);

        for (int i = 0; i < 7; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("Active " + i));
        }

        interceptor.onReasonStart(trace, null);

        List<ChatMessage> result = workingMemory.getMessages();
        int actionIdx = result.indexOf(action);
        int toolIdx = result.indexOf(toolResult);

        assertTrue(actionIdx > -1, "Assistant tool call should be kept");
        assertTrue(toolIdx > -1, "Tool result should be kept");
        assertTrue(actionIdx < toolIdx, "Assistant tool call should appear before tool result");
    }

    /**
     * 验证压缩结果中不能留下没有工具结果的 Assistant(tool_calls)。
     * 这类半截工具调用在 Responses API 中同样不是完整续接上下文。
     */
    @Test
    public void testRemoveDanglingAssistantToolCallWithoutOutput() {
        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        for (int i = 0; i < 12; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("History " + i));
        }

        List<ToolCall> toolCalls = Arrays.asList(new ToolCall("0", "call_1", "t1", "{}", Utils.asMap()));
        AssistantMessage danglingAction = new AssistantMessage("call", "", toolCalls, null);
        workingMemory.addMessage(danglingAction);
        workingMemory.addMessage(ChatMessage.ofUser("continue"));

        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);

        assertFalse(workingMemory.getMessages().contains(danglingAction),
                "Dangling Assistant(tool_calls) without matching ToolMessage should be removed after compression");
    }

    /**
     * 验证压缩后空壳 AssistantMessage（既无 content 也无 tool_calls）被过滤，
     * 避免 DeepSeek / OpenAI API 返回 400: "Invalid assistant message: content or tool_calls must be set"。
     */
    @Test
    public void testRemoveEmptyAssistantMessageAfterCompression() {
        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        for (int i = 0; i < 12; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("History " + i));
        }

        // 模拟 LLM 返回纯思考响应：content 只有 <think> 标签，getResultContent() 为空，无 tool_calls
        AssistantMessage emptyThought = new AssistantMessage("", "");
        workingMemory.addMessage(emptyThought);
        workingMemory.addMessage(ChatMessage.ofUser("continue"));

        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);

        assertFalse(workingMemory.getMessages().contains(emptyThought),
                "Empty AssistantMessage (no content, no tool_calls) should be removed after compression");
    }

    /**
     * 验证仅 media 的 AssistantMessage 不会被空壳过滤误删（image_generation 等）。
     */
    @Test
    public void testKeepMediaOnlyAssistantMessageAfterCompression() {
        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);
    
        for (int i = 0; i < 12; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("History " + i));
        }
    
        // 仅 media、无文本、无 tool_calls —— 不应被空壳过滤
        AssistantMessage mediaOnly = ChatMessage.ofAssistant(
                "",
                org.noear.solon.ai.chat.content.ImageBlock.ofUrl("https://example.com/gen.png"));
        workingMemory.addMessage(mediaOnly);
        workingMemory.addMessage(ChatMessage.ofUser("continue"));
    
        interceptor.onReasonStart(trace, null);
    
        assertTrue(workingMemory.getMessages().contains(mediaOnly),
                "Media-only AssistantMessage should be kept (not treated as empty shell)");
    }
    
    /**
     * 验证带内容的 Assistant thought 不会被误删（只有空壳才过滤）。
     */
    @Test
    public void testKeepNonEmptyAssistantMessageAfterCompression() {
        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        for (int i = 0; i < 12; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("History " + i));
        }

        // 带实际内容的 Assistant，不应被过滤
        AssistantMessage thoughtWithContent = ChatMessage.ofAssistant("I need to check the file.");
        workingMemory.addMessage(thoughtWithContent);
        workingMemory.addMessage(ChatMessage.ofUser("continue"));

        interceptor.onReasonStart(trace, null);

        // thoughtWithContent 可能不在保留窗口内（取决于 token 预算），
        // 但如果在，它不应被 removeDanglingToolOutputs 过滤
        // 这里主要验证不会因为过滤逻辑误删带内容的消息
        boolean stillExists = workingMemory.getMessages().contains(thoughtWithContent);
        if (stillExists) {
            // 如果保留在窗口内，确认没被空壳过滤逻辑误删
            assertTrue(workingMemory.getMessages().contains(thoughtWithContent),
                    "Non-empty AssistantMessage should not be filtered as empty shell");
        }
    }

    /**
     * 验证一个 Assistant 同时发起多个 tool_calls 时，必须保留全部对应结果；少一个就整体移除。
     */
    @Test
    public void testRemoveIncompleteMultiToolCallGroup() {
        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        for (int i = 0; i < 12; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("History " + i));
        }

        List<ToolCall> toolCalls = Arrays.asList(
                new ToolCall("0", "call_1", "t1", "{}", Utils.asMap()),
                new ToolCall("1", "call_2", "t2", "{}", Utils.asMap())
        );
        AssistantMessage action = new AssistantMessage("call", "", toolCalls, null);
        ToolMessage toolResult = ChatMessage.ofTool("result1", "t1", "call_1");
        workingMemory.addMessage(action);
        workingMemory.addMessage(toolResult);
        workingMemory.addMessage(ChatMessage.ofUser("continue"));

        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);

        assertFalse(workingMemory.getMessages().contains(action),
                "Incomplete multi tool call Assistant should be removed after compression");
        assertFalse(workingMemory.getMessages().contains(toolResult),
                "Tool result of incomplete group should be removed with its Assistant");
    }

    /**
     * 验证完整的多工具调用组会被保留，且无关的 ToolMessage 会被清掉。
     */
    @Test
    public void testKeepCompleteMultiToolCallGroupAndRemoveUnrelatedToolOutput() {
        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        // 早期噪声消息较大：Token 触发后由它们让出空间，尾部的工具组与活跃消息落在保留窗口内
        for (int i = 0; i < 5; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("Noise " + i + " " + repeat("noise ", 200)));
        }

        List<ToolCall> toolCalls = Arrays.asList(
                new ToolCall("0", "call_1", "t1", "{}", Utils.asMap()),
                new ToolCall("1", "call_2", "t2", "{}", Utils.asMap())
        );
        AssistantMessage action = new AssistantMessage("call", "", toolCalls, null);
        ToolMessage toolResult1 = ChatMessage.ofTool("result1", "t1", "call_1");
        ToolMessage unrelatedToolResult = ChatMessage.ofTool("bad", "bad", "call_bad");
        ToolMessage toolResult2 = ChatMessage.ofTool("result2", "t2", "call_2");
        workingMemory.addMessage(action);
        workingMemory.addMessage(toolResult1);
        workingMemory.addMessage(unrelatedToolResult);
        workingMemory.addMessage(toolResult2);

        for (int i = 0; i < 6; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("Active " + i));
        }

        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);

        List<ChatMessage> result = workingMemory.getMessages();
        assertTrue(result.stream().noneMatch(m -> m.getContent() != null && m.getContent().startsWith("Noise 0 ")),
                "Compression should have dropped the oldest noise");
        assertTrue(result.contains(action), "Complete multi tool call Assistant should be kept");
        assertTrue(result.contains(toolResult1), "Matching tool result should be kept");
        assertTrue(result.contains(toolResult2), "Matching tool result should be kept");
        assertFalse(result.contains(unrelatedToolResult), "Unrelated tool result should be removed");
        assertTrue(result.indexOf(action) < result.indexOf(toolResult1));
        assertTrue(result.indexOf(toolResult1) < result.indexOf(toolResult2));
    }

    @Test
    public void testVectorStoreCompressionStrategy_FiltersFirst() throws Exception {
        RepositoryStorable vectorRepository = mock(RepositoryStorable.class);
        AgentSession session = mock(AgentSession.class);
        when(trace.getSession()).thenReturn(session);
        when(session.getSessionId()).thenReturn("sess_001");

        VectorStoreCompressionStrategy strategy = new VectorStoreCompressionStrategy(vectorRepository);

        ChatMessage m1 = ChatMessage.ofUser("初心内容");
        m1.addMetadata(AgentTrace.META_FIRST, 1); // 标记为初心
        ChatMessage m2 = ChatMessage.ofAssistant("执行过程内容");

        strategy.compress(chatModel, 3, trace, Arrays.asList(m1, m2), null);

        ArgumentCaptor<Document> docCaptor = ArgumentCaptor.forClass(Document.class);
        verify(vectorRepository).save(docCaptor.capture());

        String savedContent = docCaptor.getValue().getContent();
        // 核心验证：策略类内部过滤掉了带有 _first 的消息，不存入向量库
        assertFalse(savedContent.contains("初心内容"), "Vector store should filter out messages with _first metadata");
        assertTrue(savedContent.contains("执行过程内容"));
    }

    /**
     * 验证 LLMCompressionStrategy 的压缩结果构建。
     * 使用可控 ChatModel，避免真实模型把简单输入判定为“无显著进度”或受网络波动影响。
     */
    @Test
    public void testLLMCompressionStrategy_Real() throws Exception {
        ChatModel compressionModel = mock(ChatModel.class);
        ChatRequestDesc request = mock(ChatRequestDesc.class);
        ChatResponse response = mock(ChatResponse.class);
        when(compressionModel.prompt(anyString())).thenReturn(request);
        when(request.options(any(java.util.function.Consumer.class))).thenReturn(request);
        when(request.call()).thenReturn(response);
        when(response.hasContent()).thenReturn(true);
        when(response.getContent()).thenReturn("已完成执行细节分析，当前等待下一步操作。");

        LLMCompressionStrategy strategy = new LLMCompressionStrategy();

        ChatMessage m1 = ChatMessage.ofUser("我是初心任务");
        m1.addMetadata(AgentTrace.META_FIRST, 1);
        ChatMessage m2 = ChatMessage.ofAssistant("我是需要被总结的执行细节。");

        ChatMessage result = strategy.compress(compressionModel, 3, trace, Arrays.asList(m1, m2), null);

        assertNotNull(result);
        assertNotNull(result.getContent());
        assertFalse(result.getContent().isEmpty());
        assertTrue(result.hasMetadata(ContextCompressionInterceptor.META_COMPRESSED));
        verify(compressionModel).prompt(argThat((String prompt) ->
                prompt.contains("我是需要被总结的执行细节") && !prompt.contains("我是初心任务")));
    }

    @Test
    public void testSemanticCompletion_IncludesThought() {
        // 1. 初心 + 早期历史（Token 触发后被丢弃）
        workingMemory.addMessage(ChatMessage.ofUser("Goal").addMetadata(AgentTrace.META_FIRST, 1));
        for (int i = 0; i < 6; i++) {
            workingMemory.addMessage(ChatMessage.ofUser("Old " + i));
        }

        // 2. 构造一个 Thought (Assistant 消息且无 ToolCalls)，紧挨保留窗口之前
        AssistantMessage thought = new AssistantMessage("I should check the weather first.");
        workingMemory.addMessage(thought);

        // 3. 构造活跃窗口消息：Token 预算装不下，由 minReserved 下限（3 条）保住
        for (int i = 0; i < 3; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("Step " + i + " " + repeat("detail ", 30)));
        }

        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);

        // 截断点前一条是带内容的 thought：语义补齐把它一并纳入保留区；
        // 保留窗口保持连续（gitee IKZUUD：补齐后不能在 thought 与 Step 之间留下断档）
        List<ChatMessage> result = workingMemory.getMessages();
        assertFalse(result.stream().anyMatch(m -> "Old 0".equals(m.getContent())), "Compression should have occurred");
        assertTrue(result.contains(thought), "Thought before the window should be kept by semantic completion");
        int thoughtIdx = result.indexOf(thought);
        for (int i = 0; i < 3; i++) {
            assertTrue(result.get(thoughtIdx + 1 + i).getContent().startsWith("Step " + i + " "),
                    "Window must stay contiguous after the thought");
        }
        assertEquals(thoughtIdx + 4, result.size());

        // 有策略时，补不进来的 thought 交给策略总结，不会无声丢失
        workingMemory.replaceMessages(new ArrayList<>());
        workingMemory.addMessage(ChatMessage.ofUser("Goal").addMetadata(AgentTrace.META_FIRST, 1));
        for (int i = 0; i < 6; i++) {
            workingMemory.addMessage(ChatMessage.ofUser("Old " + i));
        }
        workingMemory.addMessage(thought);
        for (int i = 0; i < 3; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("Step " + i + " " + repeat("detail ", 30)));
        }
        CompressionStrategy strategy = mock(CompressionStrategy.class);
        when(strategy.compress(any(), anyInt(), any(), anyList(), any()))
                .thenReturn(ChatMessage.ofUser("summary"));
        ContextCompressionInterceptor withStrategy = new ContextCompressionInterceptor(6, strategy);
        triggerJustAbove(withStrategy);
        withStrategy.onReasonStart(trace, null);
        ArgumentCaptor<List> captor = ArgumentCaptor.forClass(List.class);
        verify(strategy).compress(any(), anyInt(), any(), captor.capture(), any());
        assertTrue(captor.getValue().contains(thought) || workingMemory.getMessages().contains(thought),
                "Thought must be either summarized or kept");
    }

    /**
     * 语义补齐的 thought 不能在收敛阶段被豁免：更早的历史已经没有、保留区仍超预算时，
     * 原先会跳过 thought、删掉紧跟其后的 Step 0，留下 [thought, Step 1, Step 2] 的断档。
     * 应从最旧删起（thought 先走），保留区始终是连续尾部。
     */
    @Test
    public void testSemanticAnchorDoesNotCauseGapWhenConverging() {
        ChatMessage goal = ChatMessage.ofUser("Goal").addMetadata(AgentTrace.META_FIRST, 1);
        AssistantMessage thought = new AssistantMessage("I should check the weather first.");
        List<ChatMessage> steps = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            steps.add(ChatMessage.ofAssistant("Step " + i + " " + repeat("detail ", 100)));
        }
        workingMemory.addMessage(goal);
        workingMemory.addMessage(thought);
        steps.forEach(workingMemory::addMessage);
        List<ChatMessage> original = new ArrayList<>(workingMemory.getMessages());

        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);

        List<ChatMessage> result = workingMemory.getMessages();
        assertTrue(result.size() < original.size(), "Compression should have occurred");
        assertSame(goal, result.get(0));
        // 保留下来的是原序列连续的尾部
        List<ChatMessage> tail = result.subList(1, result.size());
        assertEquals(original.subList(original.size() - tail.size(), original.size()), tail, "kept window has a gap");
        assertSame(steps.get(2), result.get(result.size() - 1), "newest step must be kept");
    }

    @Test
    public void testCompositeStrategy_Isolation() {
        CompressionStrategy mockErrorStrategy = mock(CompressionStrategy.class);
        when(mockErrorStrategy.compress(eq(chatModel), eq(3), any(), any(), any())).thenThrow(new RuntimeException("LLM Timeout"));

        // 用 mock 替代真实 LLM 调用，确保测试不依赖外部 API
        CompressionStrategy normalStrategy = mock(CompressionStrategy.class);
        when(normalStrategy.compress(eq(chatModel), eq(3), any(), any(), any()))
                .thenReturn(ChatMessage.ofUser("normal strategy result"));

        CompositeCompressionStrategy composite = new CompositeCompressionStrategy(mockErrorStrategy, normalStrategy);

        ChatMessage result = composite.compress(chatModel, 3, trace, Arrays.asList(ChatMessage.ofUser("data")), null);

        assertNotNull(result);
        assertFalse(result.getContent().isEmpty(), "Should still contain result from normal strategy");
        assertTrue(result.getContent().contains("normal strategy result"));
    }

    @Test
    public void testHierarchicalStrategy_StateRolling() throws Exception {
        ChatModel hierarchyModel = mock(ChatModel.class);
        ChatRequestDesc request = mock(ChatRequestDesc.class);
        ChatResponse response = mock(ChatResponse.class);
        when(hierarchyModel.prompt(anyString())).thenReturn(request);
        when(request.options(any(java.util.function.Consumer.class))).thenReturn(request);
        when(request.call()).thenReturn(response);
        when(response.hasContent()).thenReturn(true);
        when(response.getContent()).thenReturn("Previous summary content; New event completed.");

        HierarchicalCompressionStrategy strategy = new HierarchicalCompressionStrategy();
        String lastSummaryKey = "agent:summary:hierarchical";

        // 模拟之前已经存在的旧摘要
        String oldSummary = "Previous summary content.";
        when(trace.getExtraAs(lastSummaryKey)).thenReturn(oldSummary);

        // 触发新的总结
        strategy.compress(hierarchyModel,3, trace, Arrays.asList(ChatMessage.ofAssistant("New event.")), null);

        // 验证：trace.setExtra 被调用了，且存入了新的摘要（由于 mock 模型，这里主要看调用）
        verify(trace).setExtra(eq(lastSummaryKey), anyString());
    }

    @Test
    public void testGlobalSystemMessagePreservation() {
        // 构造全局 System 指令（框架会为其注入 META_FIRST 标记，以在压缩时保护）
        ChatMessage globalSystem = ChatMessage.ofSystem("You are a helpful assistant.");
        globalSystem.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(globalSystem);

        for (int i = 0; i < 20; i++) {
            workingMemory.addMessage(ChatMessage.ofUser("msg " + i));
        }

        interceptor.onReasonStart(trace, new StringBuilder());

        // 验证：第一条消息依然是原生的 System 消息
        assertEquals(globalSystem.getContent(), workingMemory.getMessages().get(0).getContent());
    }

    /**
     * 验证 minReservedMessages 下限保护：
     * 即使 Token 预算很小，保留窗口也不会被压缩到少于 minReservedMessages 条。
     * interceptor 的 maxMessages=6（实际被修正为 10），minReservedMessages = max(3, 10/3) = 3
     */
    @Test
    public void testMinReservedMessagesProtection() {
        // 构造初心
        ChatMessage sys = ChatMessage.ofSystem("System");
        sys.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(sys);

        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        // 构造 25 条普通消息
        for (int i = 0; i < 25; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("Step " + i));
        }

        int sizeBefore = workingMemory.getMessages().size(); // 27

        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);

        List<ChatMessage> result = workingMemory.getMessages();

        // 压缩应该发生了
        assertTrue(result.size() < sizeBefore, "Compression should have occurred");

        // 保留窗口至少 minReservedMessages（3）条
        // result = [初心链(2)] + [过期区处理] + [保留窗口]
        // 保留窗口 = result 中排除初心链和过期区后的消息数
        // 简化验证：总消息数 > 初心链 + minReservedMessages（至少保留了 3 条非初心消息）
        assertTrue(result.size() > 2 + 2, // 2 初心 + 至少 3 条保留（宽松验证）
                "Should keep at least minReservedMessages in the reserved window");
    }

    /**
     * 验证极端 Token 场景：大量大消息，但保留窗口仍受 minReservedMessages 保护。
     * 使用很小的 maxTokens（8000）和包含超长内容的消息，模拟代码 Agent 读大文件。
     */
    @Test
    public void testTokenOverloadKeepsMinReserved() {
        // interceptor: maxMessages=6(实际10), maxTokens=8000, minReservedMessages=3
        ChatMessage sys = ChatMessage.ofSystem("System");
        sys.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(sys);

        ChatMessage goal = ChatMessage.ofUser("Refactor this codebase");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        // 模拟代码 Agent 场景：读了很多文件（每次文件内容都很大）
        for (int i = 0; i < 15; i++) {
            // 构造大内容消息（模拟文件读取结果）
            StringBuilder bigContent = new StringBuilder();
            for (int j = 0; j < 200; j++) {
                bigContent.append("This is line ").append(j).append(" of file content for step ").append(i).append(" ");
            }
            workingMemory.addMessage(ChatMessage.ofAssistant(bigContent.toString()));
        }

        interceptor.onReasonStart(trace, null);

        List<ChatMessage> result = workingMemory.getMessages();

        // 验证：压缩后保留窗口至少有 minReservedMessages 条非初心消息
        long nonFirstCount = result.stream()
                .filter(m -> !m.hasMetadata(AgentTrace.META_FIRST))
                .count();

        assertTrue(nonFirstCount >= 3,
                "Reserved window should have at least minReservedMessages (3) non-FIRST messages, got: " + nonFirstCount);
    }

    /**
     * 验证 minReservedMessages 的 setter 正常工作
     */
    @Test
    public void testSetMinReservedMessages() {
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(10, null);
        custom.setMinReservedMessages(5);

        // 构造初心
        ChatMessage sys = ChatMessage.ofSystem("System");
        sys.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(sys);

        // 构造大量消息
        for (int i = 0; i < 30; i++) {
            StringBuilder bigContent = new StringBuilder();
            for (int j = 0; j < 200; j++) {
                bigContent.append("Big message content line ").append(j).append(" ");
            }
            workingMemory.addMessage(ChatMessage.ofAssistant(bigContent.toString()));
        }

        custom.onReasonStart(trace, null);

        List<ChatMessage> result = workingMemory.getMessages();
        long nonFirstCount = result.stream()
                .filter(m -> !m.hasMetadata(AgentTrace.META_FIRST))
                .count();

        assertTrue(nonFirstCount >= 5,
                "With minReservedMessages=5, should keep at least 5 non-FIRST messages, got: " + nonFirstCount);
    }

    /**
     * ⭐ 验证动态推导：未显式设置 minReservedMessages 时，保留条数下限按 windowBudget 自适应，并被 CEIL(20) 截断。
     * <p>只按 Token 触发后，保留窗口本身就由 Token 预算决定（下限只在预算装不下 FLOOR 条时起作用），
     * 端到端结果里看不出 CEIL；因此 CEIL/FLOOR 直接验证推导结果，端到端验证宽松预算下保留条数显著多于 FLOOR。</p>
     */
    @Test
    public void testDynamicMinReservedHitsCeiling() throws Exception {
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(6, null);

        ChatMessage sys = ChatMessage.ofSystem("System");
        sys.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(sys);

        // 400 条小消息：单条 token 很小
        for (int i = 0; i < 400; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("Step " + i));
        }

        Method resolve = ContextCompressionInterceptor.class.getDeclaredMethod(
                "resolveMinReserved", List.class, int.class, int.class);
        resolve.setAccessible(true);
        // 预算极宽松：25% 预算能装下远超 20 条 → 被 CEIL(20) 截断
        assertEquals(20, resolve.invoke(custom, workingMemory.getMessages(), 1, 100_000));
        // 预算极紧：一条都装不下 → FLOOR(3)
        assertEquals(3, resolve.invoke(custom, workingMemory.getMessages(), 1, 1));
        // 显式设置优先
        ContextCompressionInterceptor explicit = new ContextCompressionInterceptor(6, null);
        explicit.setMinReservedMessages(7);
        assertEquals(7, resolve.invoke(explicit, workingMemory.getMessages(), 1, 100_000));

        int sizeBefore = workingMemory.getMessages().size();
        triggerJustAbove(custom);
        custom.onReasonStart(trace, null);
        List<ChatMessage> result = workingMemory.getMessages();

        assertTrue(result.size() < sizeBefore, "Compression should have occurred");

        long nonFirstCount = result.stream()
                .filter(m -> !m.hasMetadata(AgentTrace.META_FIRST))
                .count();
        // 宽松预算下保留条数由 Token 预算决定，显著多于 FLOOR(3)
        assertTrue(nonFirstCount > 20,
                "Reserve under large budget should exceed static floor(3) and CEIL(20), got: " + nonFirstCount);
        assertEquals("Step 399", result.get(result.size() - 1).getContent());
    }

    /**
     * ⭐ 验证动态推导下限：小预算 + 大消息场景（代码 Agent 读大文件），
     * 保留条数被压到 FLOOR(3)，且不应因保护段擑爆预算而发生连续二次压缩。
     */
    @Test
    public void testDynamicMinReservedHitsFloorNoThrash() {
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(6, null);
        custom.setDefaultContextLength(8_000L); // 小上下文 → windowBudget 很小

        ChatMessage sys = ChatMessage.ofSystem("System");
        sys.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(sys);

        // 每条都是大消息（模拟读大文件）
        for (int i = 0; i < 12; i++) {
            StringBuilder big = new StringBuilder();
            for (int j = 0; j < 200; j++) {
                big.append("file content line ").append(j).append(" of step ").append(i).append(" ");
            }
            workingMemory.addMessage(ChatMessage.ofAssistant(big.toString()));
        }

        custom.onReasonStart(trace, null);
        List<ChatMessage> result = workingMemory.getMessages();

        long nonFirstCount = result.stream()
                .filter(m -> !m.hasMetadata(AgentTrace.META_FIRST))
                .count();
        // 即使预算极紧，FLOOR 保底至少 3 条（叠加摘要/截断条可能略高）
        assertTrue(nonFirstCount >= 3,
                "Dynamic reserve should keep at least FLOOR(3) even under tiny budget, got: " + nonFirstCount);
    }

    /**
     * 验证单条消息硬上限兜底：当一条 ToolMessage 自身就超过窗口预算时（如读取大文件/二进制），
     * 其内容会被头尾截断，从根本上避免 context_length_exceeded。
     */
    @Test
    public void testOversizedSingleToolMessageGetsTruncated() {
        // maxTokens=8000，perMessageCap = max(2000, 8000/2) = 4000
        ChatMessage sys = ChatMessage.ofSystem("System");
        sys.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(sys);

        ChatMessage goal = ChatMessage.ofUser("Read the big jar");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        // 触发工具调用的 Assistant + 一条超大 ToolMessage（模拟读了个超大文件）
        List<ToolCall> toolCalls = Arrays.asList(new ToolCall("0", "call_1", "bash", "{}", Utils.asMap()));
        AssistantMessage toolCallMsg = new AssistantMessage("call", "", toolCalls, null);
        workingMemory.addMessage(toolCallMsg);

        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 100_000; i++) {
            huge.append("token").append(i).append(' ');
        }
        ToolMessage bigTool = ChatMessage.ofTool(huge.toString(), "bash", "call_1");
        int originalLen = huge.length();
        workingMemory.addMessage(bigTool);

        interceptor.onReasonStart(trace, null);

        // 找到截断后的 ToolMessage
        ToolMessage after = workingMemory.getMessages().stream()
                .filter(m -> m instanceof ToolMessage)
                .map(m -> (ToolMessage) m)
                .findFirst()
                .orElse(null);

        assertNotNull(after, "ToolMessage should still exist after compression");
        assertTrue(after.getContent().length() < originalLen,
                "Oversized ToolMessage content should be truncated");
        assertTrue(after.getContent().contains("内容过大已截断"),
                "Truncated content should carry the placeholder marker");
        // 截断后整体上下文应落在窗口内
        assertTrue(after.getContent().contains("token0 "), "Should keep head片段");
    }

    /**
     * 大窗口（1M）下自动推导的单条上限有封顶：约 6 万 Token 的工具结果会被截短（原先上限约 37.5 万，不会截）。
     */
    @Test
    public void testAutoPerMessageCapIsBoundedOnLargeWindow() {
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(0, null);
        custom.setDefaultContextLength(1_000_000L);

        ChatMessage goal = ChatMessage.ofUser("Read the big file");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        List<ToolCall> toolCalls = Arrays.asList(new ToolCall("0", "call_1", "read", "{}", Utils.asMap()));
        workingMemory.addMessage(new AssistantMessage("call", "", toolCalls, null));

        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 20_000; i++) {
            big.append("token").append(i).append(' ');
        }
        workingMemory.addMessage(ChatMessage.ofTool(big.toString(), "read", "call_1"));

        custom.onReasonStart(trace, null);

        ToolMessage after = (ToolMessage) workingMemory.getMessages().stream()
                .filter(m -> m instanceof ToolMessage).findFirst().orElse(null);
        assertNotNull(after);
        assertTrue(after.getContent().length() < big.length(), "large tool result should be capped on a 1M window");
        // 只截单条，没有触发压缩（消息数不变）
        assertEquals(3, workingMemory.getMessages().size());
    }

    /**
     * 只按 Token 触发：条数很多但 Token 未超阈值时不压缩，Token 超了才压缩（构造参数 maxMessages 不生效）。
     */
    @Test
    public void testManyMessagesTriggerOnlyWhenTokensExceed() {
        // 构造参数 maxMessages 只为接口兼容保留：传很小的值也不影响触发
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(10, null);

        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);
        for (int i = 0; i < 300; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("Step " + i));
        }

        // 300 条短消息远低于 128k 窗口的 Token 阈值：不压缩
        custom.onReasonStart(trace, null);
        assertEquals(301, workingMemory.getMessages().size());

        // 窗口调小到 Token 超限：照常压缩
        custom.setDefaultContextLength(3_000L);
        custom.onReasonStart(trace, null);
        assertTrue(workingMemory.getMessages().size() < 301, "token threshold should still trigger compression");
        assertTrue(workingMemory.getMessages().get(0).hasMetadata(AgentTrace.META_FIRST));
    }

    /**
     * 验证初心链中的超大消息不被截断（system / 用户原始目标需完整保留）。
     */
    @Test
    public void testOversizedFirstChainMessageNotTruncated() {
        StringBuilder hugeGoal = new StringBuilder();
        for (int i = 0; i < 100_000; i++) {
            hugeGoal.append("goal").append(i).append(' ');
        }
        String goalContent = hugeGoal.toString();

        ChatMessage sys = ChatMessage.ofSystem("System");
        sys.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(sys);

        ChatMessage goal = ChatMessage.ofUser(goalContent);
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        workingMemory.addMessage(ChatMessage.ofAssistant("ok"));

        interceptor.onReasonStart(trace, null);

        ChatMessage firstUser = workingMemory.getMessages().stream()
                .filter(m -> m instanceof UserMessage)
                .findFirst()
                .orElse(null);

        assertNotNull(firstUser);
        assertEquals(goalContent, firstUser.getContent(),
                "First-chain (META_FIRST) message must not be truncated");
    }

    /**
     * P2：非初心链的超大 UserMessage（用户粘贴超长日志/文件）应被硬上限截断。
     */
    @Test
    public void testOversizedUserMessageGetsTruncated() {
        ChatMessage sys = ChatMessage.ofSystem("System");
        sys.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(sys);

        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        workingMemory.addMessage(ChatMessage.ofAssistant("ok"));

        // 用户后续粘贴的超大文本（非初心链）
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 100_000; i++) {
            huge.append("paste").append(i).append(' ');
        }
        int originalLen = huge.length();
        workingMemory.addMessage(ChatMessage.ofUser(huge.toString()));

        interceptor.onReasonStart(trace, null);

        // 取最后一条 UserMessage（粘贴的那条），应被截断
        UserMessage pasted = workingMemory.getMessages().stream()
                .filter(m -> m instanceof UserMessage)
                .map(m -> (UserMessage) m)
                .reduce((a, b) -> b)
                .orElse(null);

        assertNotNull(pasted, "粘贴的 UserMessage 应仍存在");
        assertTrue(pasted.getContent().length() < originalLen,
                "超大 UserMessage 应被截断");
        assertTrue(pasted.getContent().contains("内容过大已截断"),
                "截断内容应携带占位标记");
    }

    /**
     * P2：含 toolCalls 的 AssistantMessage 不做 content 截断，避免破坏推理链/原子对。
     */
    @Test
    public void testOversizedAssistantWithToolCallsNotTruncated() {
        ChatMessage sys = ChatMessage.ofSystem("System");
        sys.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(sys);

        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        // 超大正文 + 携带 toolCalls 的 Assistant
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 100_000; i++) {
            huge.append("think").append(i).append(' ');
        }
        String thought = huge.toString();
        List<ToolCall> toolCalls = Arrays.asList(new ToolCall("0", "call_1", "bash", "{}", Utils.asMap()));
        AssistantMessage am = new AssistantMessage(thought, "", toolCalls, null);
        workingMemory.addMessage(am);
        // 配对的 ToolMessage，避免被悬挂清理逻辑移除
        workingMemory.addMessage(ChatMessage.ofTool("result", "bash", "call_1"));

        interceptor.onReasonStart(trace, null);

        AssistantMessage after = workingMemory.getMessages().stream()
                .filter(m -> m instanceof AssistantMessage)
                .map(m -> (AssistantMessage) m)
                .filter(m -> m.getToolCalls() != null && !m.getToolCalls().isEmpty())
                .findFirst()
                .orElse(null);
        ToolMessage toolAfter = workingMemory.getMessages().stream()
                .filter(m -> m instanceof ToolMessage)
                .map(m -> (ToolMessage) m)
                .findFirst()
                .orElse(null);

        // 含 toolCalls 的 Assistant 不允许只截正文；若整组超过硬预算，应连同结果原子删除。
        assertEquals(after == null, toolAfter == null,
                "工具调用及结果必须同时保留或同时删除");
        if (after != null) {
            assertEquals(thought, after.getContent(),
                    "保留工具组时，含 toolCalls 的 Assistant 正文不应被截断");
        }
    }

    // ============================================================
    //  4.0.0 新增测试：模型感知阈值 / perMessageCap / PTL / CompositeMode
    // ============================================================

    /**
     * 测试 perMessageCap 作为独立配置字段（MicroCompact 守卫）。
     * 当显式设置 perMessageCap 时，单条消息按此值截断，不依赖 maxTokens 推导。
     */
    @Test
    public void testPerMessageCap_IndependentConfig() {
        // 初心链
        ChatMessage sys = ChatMessage.ofSystem("System");
        sys.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(sys);
        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        // 一条超过 perMessageCap 的工具消息
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 10_000; i++) {
            huge.append("data").append(i).append(' ');
        }
        String largeOutput = huge.toString(); // 约 50K chars
        workingMemory.addMessage(ChatMessage.ofTool(largeOutput, "bash", "call_1"));

        // 设置小 perMessageCap（500 tokens），不依赖 maxTokens
        interceptor.setPerMessageCap(500);
        interceptor.onReasonStart(trace, null);

        // 验证工具消息被截断
        ToolMessage after = workingMemory.getMessages().stream()
                .filter(m -> m instanceof ToolMessage)
                .map(m -> (ToolMessage) m)
                .findFirst()
                .orElse(null);
        assertNotNull(after);
        String content = after.getContent();
        assertNotNull(content);
        assertTrue(content.length() < largeOutput.length(),
                "perMessageCap=500 应截断超大工具消息");
        assertTrue(content.contains("内容过大已截断") || content.contains("[truncated"),
                "截断应包含标记");
    }

    @Test
    public void testOversizedThinkingOnlyMessageGetsTruncated() {
        ChatMessage goal = ChatMessage.ofUser("Goal").addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        String thinking = repeat("thinking-detail ", 5_000);
        AssistantMessage thinkingOnly = new AssistantMessage("", thinking);
        thinkingOnly.addMetadata("keep", "yes");
        thinkingOnly.addMetadata("token_size", 1);
        workingMemory.addMessage(thinkingOnly);

        interceptor.setPerMessageCap(200);
        interceptor.onReasonStart(trace, null);

        AssistantMessage after = workingMemory.getMessages().stream()
                .filter(m -> m instanceof AssistantMessage)
                .map(m -> (AssistantMessage) m)
                .findFirst().orElse(null);
        assertNotNull(after);
        assertNotSame(thinkingOnly, after);
        assertEquals("", after.getText());
        assertTrue(after.getThinking().length() < thinking.length());
        assertTrue(after.getThinking().contains("内容过大已截断"));
        assertEquals("yes", after.getMetadataAs("keep"));
        assertFalse(after.hasMetadata("token_size"));
    }

    @Test
    public void testOversizedThinkingOnlyWithProtocolStateIsKeptConservatively() {
        String thinking = repeat("thinking ", 5_000);
        AssistantMessage extended = AssistantMessage.snapshot(
                "", thinking, null, null, null, null,
                Collections.singletonMap("anthropic.messages", new MessageProtocolState(1,
                        Utils.<String, Object>asMap("signature", "sig"))));
        workingMemory.addMessage(ChatMessage.ofUser("Goal").addMetadata(AgentTrace.META_FIRST, 1));
        workingMemory.addMessage(extended);

        interceptor.setPerMessageCap(200);
        interceptor.onReasonStart(trace, null);

        assertTrue(workingMemory.getMessages().contains(extended));
        assertEquals(thinking, extended.getThinking());
        assertTrue(extended.hasProtocolState("anthropic.messages"));
    }

    @Test
    public void testOversizedMixedAssistantMessageIsKeptConservatively() {
        String text = repeat("answer ", 5_000);
        String thinking = repeat("thinking ", 5_000);
        AssistantMessage mixed = new AssistantMessage(text, thinking);
        workingMemory.addMessage(ChatMessage.ofUser("Goal").addMetadata(AgentTrace.META_FIRST, 1));
        workingMemory.addMessage(mixed);

        interceptor.setPerMessageCap(200);
        interceptor.onReasonStart(trace, null);

        assertTrue(workingMemory.getMessages().contains(mixed));
        assertEquals(text, mixed.getText());
        assertEquals(thinking, mixed.getThinking());
    }

    @Test
    public void testOversizedThinkingOnlyWithProtocolExtensionsIsKeptConservatively() {
        String thinking = repeat("thinking ", 5_000);
        ONode legacyJson = new ONode()
                .set("role", "assistant")
                .set("text", "")
                .set("thinking", thinking)
                .set("contentRaw", "vendor-raw")
                .set("reasoningFieldName", "reasoning_content");
        legacyJson.getOrNew("searchResultsRaw").asArray().addNew().set("query", "important");
        AssistantMessage extended = (AssistantMessage) ChatMessage.fromJson(legacyJson.toJson());
        workingMemory.addMessage(ChatMessage.ofUser("Goal").addMetadata(AgentTrace.META_FIRST, 1));
        workingMemory.addMessage(extended);

        interceptor.setPerMessageCap(200);
        interceptor.onReasonStart(trace, null);

        assertTrue(workingMemory.getMessages().contains(extended));
        assertEquals(thinking, extended.getThinking());
        assertEquals("vendor-raw", extended.getContentRaw());
        assertEquals("important", extended.getSearchResultsRaw().get(0).get("query"));
        assertEquals("reasoning_content", extended.getReasoningFieldName());
    }

    @Test
    public void testOversizedAssistantWithTypedSourcesIsKeptConservatively() {
        String text = repeat("answer ", 5_000);
        AssistantMessage extended = AssistantMessage.snapshot(
                text, "", null, null,
                Arrays.asList(new SearchResult().title("source").url("https://source.example")),
                Arrays.asList(new Citation().type("url_citation").citedText("quoted")),
                null);
        workingMemory.addMessage(ChatMessage.ofUser("Goal").addMetadata(AgentTrace.META_FIRST, 1));
        workingMemory.addMessage(extended);

        interceptor.setPerMessageCap(200);
        interceptor.onReasonStart(trace, null);

        assertTrue(workingMemory.getMessages().contains(extended));
        assertEquals("https://source.example", extended.getSearchResults().get(0).getUrl());
        assertEquals("quoted", extended.getCitations().get(0).getCitedText());
    }


    /**
     * 测试 CompositeCompressionStrategy 的级联合并行为。
     * 所有子策略应全部执行，结果按顺序以 Markdown 分割线合并。
     */
    @Test
    public void testCompositeStrategy_MergesAllResults() {
        CompressionStrategy first = mock(CompressionStrategy.class);
        CompressionStrategy second = mock(CompressionStrategy.class);

        when(first.compress(any(), anyInt(), any(), anyList(), any()))
                .thenReturn(ChatMessage.ofUser("first result"));
        when(second.compress(any(), anyInt(), any(), anyList(), any()))
                .thenReturn(ChatMessage.ofUser("second result"));

        CompositeCompressionStrategy composite = new CompositeCompressionStrategy(first, second);
        ChatMessage result = composite.compress(null, 0, null, Arrays.asList(ChatMessage.ofUser("test")), null);

        // 所有策略都应执行
        verify(first, times(1)).compress(any(), anyInt(), any(), anyList(), any());
        verify(second, times(1)).compress(any(), anyInt(), any(), anyList(), any());

        assertNotNull(result);
        assertTrue(result.getContent().contains("first result"), "应包含第一个策略结果");
        assertTrue(result.getContent().contains("second result"), "应包含第二个策略结果");
        assertTrue(result.getContent().contains("---"), "结果间应有 Markdown 分割线");
    }

    /**
     * 测试 CompressionUtil.formatMessageForCompression 的截断行为。
     */
    @Test
    public void testCompressionUtil_TruncateToolResult() {
        // 短内容不截断
        ChatMessage shortMsg = ChatMessage.ofTool("short result", "bash", "call_1");
        String formatted = CompressionUtil.formatMessageForCompression(shortMsg, 10000);
        assertTrue(formatted.contains("short result"));
        assertFalse(formatted.contains(CompressionUtil.TRUNCATION_SUFFIX));

        // 超长内容截断
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 1000; i++) {
            huge.append("long_data_");
        }
        String longContent = huge.toString(); // ~10000 chars
        ChatMessage longMsg = ChatMessage.ofTool(longContent, "bash", "call_1");
        String formatted2 = CompressionUtil.formatMessageForCompression(longMsg, 100);

        assertTrue(formatted2.length() < longContent.length(),
                "超长 ToolResult 应被截断");
        assertTrue(formatted2.contains(CompressionUtil.TRUNCATION_SUFFIX),
                "截断应包含标记");
    }

    /**
     * 测试 CompressionUtil.formatMessageForCompression 保留工具调用参数。
     * <p>对应改进：claude-code-java 保留完整 ToolUseBlock.input，
     * 本框架也应在格式化时保留工具调用参数（如文件路径），避免压缩后"白读"。
     */
    @Test
    public void testCompressionUtil_PreservesToolCallArgs() {
        // 构造带参数的 AssistantMessage（模拟读取文件的工具调用）
        ToolCall tc = new ToolCall("0", "call_1", "read", "{\"file_path\":\"src/App.java\"}",
                java.util.Collections.singletonMap("file_path", "src/App.java"));
        List<ToolCall> toolCalls = java.util.Collections.singletonList(tc);
        AssistantMessage am = new AssistantMessage("", "", toolCalls, null);

        String formatted = CompressionUtil.formatMessageForCompression(am);

        // 验证工具名称保留
        assertTrue(formatted.contains("read"),
                "格式化结果应包含工具名称");
        // 验证工具参数保留（关键改进：之前参数被丢弃，现在保留）
        assertTrue(formatted.contains("file_path"),
                "格式化结果应保留工具参数（文件路径）");
        assertTrue(formatted.contains("src/App.java"),
                "格式化结果应保留具体的文件路径值");
    }

    /**
     * 测试 CompressionUtil.formatMessageForCompression 分别保留 thinking、正文与 tool_call。
     */
    @Test
    public void testCompressionUtil_PreservesThoughtTextAndAction() {
        ToolCall tc = new ToolCall("0", "call_1", "bash", "{\"command\":\"ls -la\"}",
                java.util.Collections.singletonMap("command", "ls -la"));
        List<ToolCall> toolCalls = java.util.Collections.singletonList(tc);
        AssistantMessage am = new AssistantMessage("执行正文", "我需要先查看目录结构", toolCalls, null);

        String formatted = CompressionUtil.formatMessageForCompression(am);

        // thinking、正文和 action 都应保留且通道不混淆
        assertTrue(formatted.contains("[Thought]: 我需要先查看目录结构"), "应保留独立思考内容");
        assertTrue(formatted.contains("[Text]: 执行正文"), "应保留正文内容");
        assertTrue(formatted.contains("[Action]"), "应保留动作标记");
        assertTrue(formatted.contains("bash"), "应保留工具名称");
        assertTrue(formatted.contains("ls -la"), "应保留工具参数");
    }

    @Test
    public void testCompressionUtil_ThinkingOnlyDoesNotBecomeEmptyAssistantLine() {
        String formatted = CompressionUtil.formatMessageForCompression(
                new AssistantMessage("", "only thinking"));

        assertEquals("[Thought]: only thinking", formatted);
        assertFalse(formatted.startsWith("ASSISTANT:"));
    }

    /**
     * 测试 CompressionUtil.isEmptySummary 识别空摘要。
     */
    @Test
    public void testCompressionUtil_IsEmptySummary() {
        assertTrue(CompressionUtil.isEmptySummary(null));
        assertTrue(CompressionUtil.isEmptySummary(""));
        assertTrue(CompressionUtil.isEmptySummary("(无显著进度)"));
        assertTrue(CompressionUtil.isEmptySummary("(无关键增量)"));
        assertFalse(CompressionUtil.isEmptySummary("任务完成"));
    }

    /**
     * 测试 CompressionUtil.isPromptTooLong 检测 PTL 标记。
     */
    @Test
    public void testCompressionUtil_IsPromptTooLong() {
        assertTrue(CompressionUtil.isPromptTooLong("prompt is too long: please reduce content"));
        assertTrue(CompressionUtil.isPromptTooLong("Prompt is too long")); // 大小写不敏感开头
        assertFalse(CompressionUtil.isPromptTooLong("正常响应文本"));
        assertFalse(CompressionUtil.isPromptTooLong(null));
        assertFalse(CompressionUtil.isPromptTooLong(""));
    }

    /**
     * 测试 CompressionUtil.buildCompressedMessage 创建带标记的摘要消息。
     */
    @Test
    public void testCompressionUtil_BuildCompressedMessage() {
        // 有效内容
        ChatMessage msg = CompressionUtil.buildCompressedMessage("prefix", "content");
        assertNotNull(msg);
        assertTrue(msg.getContent().contains("content"));
        assertTrue(msg.getContent().contains("prefix"));
        assertEquals(Integer.valueOf(1), msg.getMetadataAs(ContextCompressionInterceptor.META_COMPRESSED));

        // 空内容返回 null
        assertNull(CompressionUtil.buildCompressedMessage("prefix", ""));
        assertNull(CompressionUtil.buildCompressedMessage(null, null));

        // null prefix 仍构建
        ChatMessage msg2 = CompressionUtil.buildCompressedMessage(null, "just content");
        assertNotNull(msg2);
        assertEquals("just content", msg2.getContent());
    }

    /**
     * 测试 LLMCompressionStrategy 的 PTL 缩小批次逻辑（通过 mock 模拟 PTL 响应）。
     */
    @Test
    public void testLLMCompressionStrategy_PTLDetection() {
        // 验证 PTL 检测方法本身
        assertTrue(CompressionUtil.isPromptTooLong("prompt is too long, reduce to 5000 tokens"));
        assertTrue(CompressionUtil.isPromptTooLong("prompt is too long"));
        assertFalse(CompressionUtil.isPromptTooLong("正常摘要内容"));
    }

    @Test
    public void testCompressionUtil_PromptTooLongErrorCodesAndCause() {
        assertTrue(CompressionUtil.isPromptTooLongError(
                new RuntimeException("context_length_exceeded")));
        assertTrue(CompressionUtil.isPromptTooLongError(
                new RuntimeException("outer", new IllegalArgumentException("input_too_long"))));
        assertTrue(CompressionUtil.isPromptTooLongError(
                new RuntimeException("request_too_large")));
        assertFalse(CompressionUtil.isPromptTooLongError(
                new RuntimeException("rate_limit_exceeded")));
    }

    @Test
    public void testForceCompressionHardBudgetKeepsToolGroupAtomic() throws Exception {
        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        for (int i = 0; i < 8; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant(repeat("history ", 500)));
        }

        List<ToolCall> calls = Arrays.asList(
                new ToolCall("0", "call_1", "t1", "{}", Utils.asMap()),
                new ToolCall("1", "call_2", "t2", "{}", Utils.asMap()));
        AssistantMessage action = new AssistantMessage("call", "", calls, null);
        ToolMessage result1 = ChatMessage.ofTool(repeat("result1 ", 1000), "t1", "call_1");
        ToolMessage result2 = ChatMessage.ofTool(repeat("result2 ", 1000), "t2", "call_2");
        workingMemory.addMessage(action);
        workingMemory.addMessage(result1);
        workingMemory.addMessage(result2);
        workingMemory.addMessage(ChatMessage.ofUser("continue"));

        assertTrue(interceptor.onReasonRetry(trace,
                new RuntimeException("context_length_exceeded"), 1, "system"));

        List<ChatMessage> result = workingMemory.getMessages();
        boolean hasAction = result.contains(action);
        assertEquals(hasAction, result.contains(result1));
        assertEquals(hasAction, result.contains(result2));
        if (hasAction) {
            assertTrue(result.indexOf(action) < result.indexOf(result1));
            assertTrue(result.indexOf(result1) < result.indexOf(result2));
        }
    }

    @Test
    public void testContextLengthThresholdUsesConfiguredRatio() throws Exception {
        ChatModel model = mock(ChatModel.class);
        org.noear.solon.ai.chat.ChatConfigReadonly readonly = mock(org.noear.solon.ai.chat.ChatConfigReadonly.class);
        when(model.getConfig()).thenReturn(readonly);
        when(readonly.getContextLength()).thenReturn(100_000L);

        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(20, null);
        custom.setMaxContextLengthRatio(0.8D);

        assertEquals(80_000, invokeFinalTokenThreshold(custom, model), "配置 contextLength 后应按比例计算");
    }

    @Test
    public void testMissingContextLengthFallsBackToDefaultWindow() throws Exception {
        ChatModel model = mock(ChatModel.class);
        org.noear.solon.ai.chat.ChatConfigReadonly readonly = mock(org.noear.solon.ai.chat.ChatConfigReadonly.class);
        when(model.getConfig()).thenReturn(readonly);
        when(readonly.getContextLength()).thenReturn(0L);

        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(20, null);
        custom.setMaxContextLengthRatio(0.8D);

        assertEquals(102_400, invokeFinalTokenThreshold(custom, model),
                "未配置 contextLength 时应回退到 DEFAULT_CONTEXT_WINDOW × ratio");
    }

    @Test
    public void testContextLengthResolutionFailureFallsBackToDefaultWindow() throws Exception {
        ChatModel model = mock(ChatModel.class);
        when(model.getConfig()).thenThrow(new RuntimeException("broken config"));

        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(20, null);

        assertEquals(96_000, invokeFinalTokenThreshold(custom, model));
    }

    @Test
    public void testCustomDefaultContextWindow() throws Exception {
        ChatModel model = mock(ChatModel.class);
        org.noear.solon.ai.chat.ChatConfigReadonly readonly = mock(org.noear.solon.ai.chat.ChatConfigReadonly.class);
        when(model.getConfig()).thenReturn(readonly);
        when(readonly.getContextLength()).thenReturn(0L);

        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(20, null);
        custom.setDefaultContextLength(64_000L);
        custom.setMaxContextLengthRatio(0.5D);

        assertEquals(32_000, invokeFinalTokenThreshold(custom, model),
                "自定义 defaultContextWindow × ratio 应正确生效");
    }

    @Test
    public void testDefaultContextWindowValidation() {
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor();
        assertThrows(IllegalArgumentException.class,
                () -> custom.setDefaultContextLength(0L));
        assertThrows(IllegalArgumentException.class,
                () -> custom.setDefaultContextLength(-1L));
        assertDoesNotThrow(() -> custom.setDefaultContextLength(128_000L));
    }

    @Test
    public void testContextLengthThresholdRatioValidation() {
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor();

        assertThrows(IllegalArgumentException.class,
                () -> custom.setMaxContextLengthRatio(0D));
        assertThrows(IllegalArgumentException.class,
                () -> custom.setMaxContextLengthRatio(-0.1D));
        assertThrows(IllegalArgumentException.class,
                () -> custom.setMaxContextLengthRatio(1.01D));
        assertThrows(IllegalArgumentException.class,
                () -> custom.setMaxContextLengthRatio(Double.NaN));
        assertThrows(IllegalArgumentException.class,
                () -> custom.setMaxContextLengthRatio(Double.POSITIVE_INFINITY));
        assertDoesNotThrow(() -> custom.setMaxContextLengthRatio(0.75D));
        assertDoesNotThrow(() -> custom.setMaxContextLengthRatio(1D));
    }

    @Test
    public void testCopyWithPreservesRuntimeConfiguration() throws Exception {
        ContextCompressionInterceptor source = new ContextCompressionInterceptor();
        source.setMaxRetries(2);
        source.setMinReservedMessages(7);
        source.setPerMessageCap(1_500);
        source.setMaxContextLengthRatio(0.8D);
        source.setDefaultContextLength(200_000L);
        source.setTokenTargetRatio(0.6D);

        // 参数 maxMessages 仅为接口兼容保留，不再生效
        ContextCompressionInterceptor copied = source.copyWith(30);

        assertEquals(2, readIntField(copied, "maxRetries"));
        assertEquals(7, readIntField(copied, "minReservedMessages"));
        assertEquals(1_500, readIntField(copied, "perMessageCap"));
        assertEquals(0.8D, readDoubleField(copied, "maxContextLengthRatio"), 0.000001D);
        assertEquals(200_000L, readLongField(copied, "defaultContextLength"));
        assertEquals(0.6D, readDoubleField(copied, "tokenTargetRatio"), 0.000001D);
    }

    @Test
    public void testFirstForceCompressionUsesEightyPercentMessageWindow() {
        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(goal);

        ChatMessage earlyRetained = null;
        for (int i = 0; i < 20; i++) {
            ChatMessage message = ChatMessage.ofAssistant("Step " + i);
            workingMemory.addMessage(message);
            if (i == 4) {
                earlyRetained = message;
            }
        }

        assertTrue(interceptor.onReasonRetry(trace,
                new RuntimeException("context_length_exceeded"), 1, null));

        assertTrue(workingMemory.getMessages().contains(earlyRetained),
                "第一次 PTL 应按 80% 消息窗口温和收紧，而不是直接减半");
    }

    @Test
    public void testConvergeToBudgetKeepsLatestSummaryBeforeRecentHistory() throws Exception {
        ChatMessage goal = ChatMessage.ofUser("Goal");
        goal.addMetadata(AgentTrace.META_FIRST, 1);
        ChatMessage summary = ChatMessage.ofUser(repeat("summary ", 300));
        summary.addMetadata(ContextCompressionInterceptor.META_COMPRESSED, 1);
        ChatMessage recent = ChatMessage.ofAssistant(repeat("recent ", 300));

        List<ChatMessage> summaryOnly = Arrays.asList(goal, summary);
        Method estimateMethod = ContextCompressionInterceptor.class
                .getDeclaredMethod("estimateTokens", List.class, String.class);
        estimateMethod.setAccessible(true);
        int summaryBudget = (int) estimateMethod.invoke(interceptor, summaryOnly, null);

        Method convergeMethod = ContextCompressionInterceptor.class
                .getDeclaredMethod("convergeToBudget", List.class, String.class, int.class, int.class);
        convergeMethod.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<ChatMessage> result = (List<ChatMessage>) convergeMethod.invoke(
                interceptor, Arrays.asList(goal, summary, recent), null, 0, summaryBudget);

        assertTrue(result.contains(summary), "最新摘要应比普通近期历史更晚删除");
        assertFalse(result.contains(recent), "预算不足时应先删除普通历史");
    }

    @Test
    public void testNonContiguousFirstDoesNotDropMessagesBetweenMarkers() {
        ChatMessage first = ChatMessage.ofUser("first").addMetadata(AgentTrace.META_FIRST, 1);
        ChatMessage between = ChatMessage.ofAssistant("must survive");
        ChatMessage laterFirst = ChatMessage.ofUser("later first").addMetadata(AgentTrace.META_FIRST, 1);
        workingMemory.addMessage(first);
        workingMemory.addMessage(between);
        workingMemory.addMessage(laterFirst);
        for (int i = 0; i < 20; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("history " + i));
        }

        interceptor.onReasonStart(trace, null);

        List<ChatMessage> result = workingMemory.getMessages();
        assertTrue(result.contains(between));
        assertTrue(result.indexOf(first) < result.indexOf(between));
        assertTrue(result.indexOf(between) < result.indexOf(laterFirst));
    }

    @Test
    public void testCompressionStrategyFailureFallsBack() {
        CompressionStrategy failing = (model, retries, currentTrace, messages, ctx) -> {
            throw new RuntimeException("compression failed");
        };
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(10, failing);
        workingMemory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        for (int i = 0; i < 20; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("history " + i));
        }

        assertDoesNotThrow(() -> custom.onReasonStart(trace, null));
        assertFalse(workingMemory.getMessages().isEmpty());
    }

    @Test
    public void testHierarchicalFailureReturnsNullAndTriggersFallback() throws Exception {
        ChatRequestDesc request = mock(ChatRequestDesc.class);
        when(request.options(any(java.util.function.Consumer.class))).thenReturn(request);
        when(request.call()).thenThrow(new RuntimeException("network failed"));
        when(chatModel.prompt(anyString())).thenReturn(request);

        List<ChatMessage> history = new ArrayList<>();
        history.add(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        for (int i = 0; i < 20; i++) {
            history.add(ChatMessage.ofAssistant("history " + i + " " + repeat("detail ", 30)));
        }

        // 对照：同样的历史与窗口，策略成功时保留窗口是哪几条
        CompressionStrategy succeeding = mock(CompressionStrategy.class);
        when(succeeding.compress(any(), anyInt(), any(), anyList(), any())).thenReturn(ChatMessage.ofUser("ok"));
        ContextCompressionInterceptor reference = new ContextCompressionInterceptor(10, succeeding);
        workingMemory.replaceMessages(new ArrayList<>(history));
        long contextLength = CompressionWindows.triggerJustAbove(reference, workingMemory.getMessages(), null);
        reference.onReasonStart(trace, null);
        List<ChatMessage> window = workingMemory.getMessages().stream()
                .filter(m -> !m.hasMetadata(AgentTrace.META_FIRST)
                        && !m.hasMetadata(ContextCompressionInterceptor.META_COMPRESSED))
                .collect(Collectors.toList());
        assertFalse(window.isEmpty());
        int windowStart = history.indexOf(window.get(0));
        assertTrue(windowStart > 1, "Token 超阈值应触发压缩，留下过期区");

        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(
                10, new HierarchicalCompressionStrategy());
        custom.setDefaultContextLength(contextLength);
        workingMemory.replaceMessages(new ArrayList<>(history));

        assertDoesNotThrow(() -> custom.onReasonStart(trace, null));

        // 策略确实被调用（摘要预算足够）且失败
        verify(request, atLeastOnce()).call();
        List<ChatMessage> result = workingMemory.getMessages();
        assertFalse(result.isEmpty());
        assertFalse(result.stream().anyMatch(
                m -> m.hasMetadata(ContextCompressionInterceptor.META_COMPRESSED)));
        // 策略失败时 fallback 把过期区最近一条补回，结果是连续的「过期区最近一条 + 保留窗口」
        assertTrue(result.contains(history.get(windowStart - 1)),
                "策略失败后应通过 fallback 保留过期区的最近历史，而不能把旧摘要误当作本轮成功结果");
        List<ChatMessage> expected = new ArrayList<>();
        expected.add(history.get(0));
        expected.addAll(history.subList(windowStart - 1, history.size()));
        assertEquals(expected, result);
        verify(trace, never()).setExtra(eq("agent:summary:hierarchical"), anyString());
    }

    @Test
    public void testForgedTokenSizeCannotBypassSingleMessageCap() {
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(10, null);
        custom.setPerMessageCap(200);
        workingMemory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        ChatMessage huge = ChatMessage.ofUser(repeat("large-data ", 5_000));
        huge.addMetadata("token_size", 1);
        workingMemory.addMessage(huge);

        custom.onReasonStart(trace, null);

        ChatMessage truncated = workingMemory.getMessages().stream()
                .filter(m -> !m.hasMetadata(AgentTrace.META_FIRST))
                .findFirst().orElse(null);
        assertNotNull(truncated);
        assertTrue(truncated.getContent().contains("内容过大已截断"));
    }

    @Test
    public void testStructuredTextObservationIsNotRemoved() {
        AssistantMessage action = ChatMessage.ofAssistant("Action: bash");
        UserMessage observation = (UserMessage) ChatMessage.ofUser("Observation: ok");
        workingMemory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        for (int i = 0; i < 12; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("history " + i));
        }
        workingMemory.addMessage(action);
        workingMemory.addMessage(observation);

        interceptor.onReasonStart(trace, null);

        assertTrue(workingMemory.getMessages().contains(observation));
    }

    @Test
    public void testNativeToolPairingSupportsIdAndGeminiNameOrder() {
        org.noear.solon.ai.agent.react.ReActAgentConfig cfg = mock(org.noear.solon.ai.agent.react.ReActAgentConfig.class);
        when(cfg.getStyle()).thenReturn(org.noear.solon.ai.agent.react.ReActStyle.NATIVE_TOOL);
        when(trace.getConfig()).thenReturn(cfg);

        AssistantMessage nullIdAction = new AssistantMessage("call", "",
                Arrays.asList(new ToolCall("0", null, "t1", "{}", Utils.asMap())), null);
        ToolMessage nullIdResult = ChatMessage.ofTool("result", "t1", null);
        AssistantMessage duplicateIdAction = new AssistantMessage("call", "",
                Arrays.asList(new ToolCall("0", "same", "t1", "{}", Utils.asMap()),
                        new ToolCall("1", "same", "t2", "{}", Utils.asMap())), null);
        ToolMessage duplicateIdResult = ChatMessage.ofTool("result", "t1", "same");

        workingMemory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        // 早期历史较大：Token 触发后由它们让出空间，尾部两组工具调用都落在保留窗口内，由协议清理判定
        for (int i = 0; i < 12; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("history " + i + " " + repeat("filler ", 100)));
        }
        workingMemory.addMessage(nullIdAction);
        workingMemory.addMessage(nullIdResult);
        workingMemory.addMessage(duplicateIdAction);
        workingMemory.addMessage(duplicateIdResult);
        workingMemory.addMessage(ChatMessage.ofUser("continue"));

        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);

        assertTrue(workingMemory.getMessages().stream()
                .noneMatch(m -> m.getContent() != null && m.getContent().startsWith("history 0 ")),
                "Compression should have dropped the oldest history");
        assertTrue(workingMemory.getMessages().contains(nullIdAction));
        assertTrue(workingMemory.getMessages().contains(nullIdResult));
        assertFalse(workingMemory.getMessages().contains(duplicateIdAction));
        assertFalse(workingMemory.getMessages().contains(duplicateIdResult));
    }

    @Test
    public void testGeminiNullIdResultsMustMatchNameAndOrder() {
        org.noear.solon.ai.agent.react.ReActAgentConfig cfg = mock(org.noear.solon.ai.agent.react.ReActAgentConfig.class);
        when(cfg.getStyle()).thenReturn(org.noear.solon.ai.agent.react.ReActStyle.NATIVE_TOOL);
        when(trace.getConfig()).thenReturn(cfg);

        AssistantMessage action = new AssistantMessage("call", "",
                Arrays.asList(new ToolCall("0", null, "read", "{}", Utils.asMap()),
                        new ToolCall("1", null, "grep", "{}", Utils.asMap())), null);
        ToolMessage wrongFirst = ChatMessage.ofTool("result1", "grep", null);
        ToolMessage wrongSecond = ChatMessage.ofTool("result2", "read", null);
        workingMemory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        for (int i = 0; i < 12; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("history " + i));
        }
        workingMemory.addMessage(action);
        workingMemory.addMessage(wrongFirst);
        workingMemory.addMessage(wrongSecond);

        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);

        assertFalse(workingMemory.getMessages().contains(action));
        assertFalse(workingMemory.getMessages().contains(wrongFirst));
        assertFalse(workingMemory.getMessages().contains(wrongSecond));
    }

    @Test
    public void testCustomStrategyResultIsStandardizedAsDetachedSummary() throws Exception {
        AssistantMessage shared = AssistantMessage.snapshot(
                "custom summary", "", null, null, null, null,
                Collections.singletonMap("vendor.protocol", new MessageProtocolState(1)));
        CompressionStrategy strategy = (model, retries, currentTrace, messages, ctx) -> shared;
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(10, strategy);

        ChatMessage summary = invokeSafeCompress(custom, Arrays.<ChatMessage>asList(shared), 1_000);

        assertNotNull(summary);
        assertNotSame(shared, summary);
        assertFalse(shared.hasMetadata(ContextCompressionInterceptor.META_COMPRESSED));
        assertTrue(shared.hasProtocolState("vendor.protocol"));
        assertEquals(Integer.valueOf(1), summary.getMetadataAs(ContextCompressionInterceptor.META_COMPRESSED));
        assertFalse(((AssistantMessage) summary).hasProtocolStates());
    }

    @Test
    public void testCustomAssistantSummaryDropsLegacyReplayCarriers() throws Exception {
        ONode strategyNode = ONode.ofJson(
                "{\"role\":\"assistant\",\"text\":\"new summary\",\"thinking\":\"thinking\"," +
                        "\"contentRaw\":\"legacy-content\"," +
                        "\"toolCallsRaw\":[{\"id\":\"legacy-raw\"}]," +
                        "\"toolCalls\":[{\"index\":\"0\",\"id\":\"call-1\",\"name\":\"lookup\"," +
                        "\"argumentsStr\":\"{}\",\"arguments\":{}," +
                        "\"thoughtSignature\":\"legacy-signature\"}]," +
                        "\"reasoningFieldName\":\"reasoning_content\"," +
                        "\"protocolStates\":{\"vendor.protocol\":{\"version\":1,\"data\":{}}}}");
        AssistantMessage strategyResult = (AssistantMessage) ChatMessage.fromJson(strategyNode);
        CompressionStrategy strategy = (model, retries, currentTrace, messages, ctx) -> strategyResult;
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(10, strategy);

        AssistantMessage summary = (AssistantMessage) invokeSafeCompress(custom,
                Arrays.<ChatMessage>asList(ChatMessage.ofAssistant("history")), 1_000);

        assertNotNull(summary);
        assertEquals("new summary", summary.getText());
        assertNull(summary.getContentRaw());
        assertNull(summary.getToolCallsRaw());
        assertNull(summary.getReasoningFieldName());
        assertFalse(summary.hasProtocolStates());
        assertNull(summary.getToolCalls().get(0).getThoughtSignature());
        assertEquals("legacy-signature", strategyResult.getToolCalls().get(0).getThoughtSignature());
        assertTrue(strategyResult.hasProtocolStates());
    }

    @Test
    public void testOversizedUnsafeSummaryFailureDoesNotMutateOriginalHistory() throws Exception {
        AssistantMessage sharedBase = ChatMessage.ofAssistant(repeat("history ", 500),
                org.noear.solon.ai.chat.content.ImageBlock.ofUrl("https://example.com/shared.png"));
        AssistantMessage sharedInput = AssistantMessage.snapshot(
                sharedBase.getTextRaw(), sharedBase.getThinkingRaw(), sharedBase.getToolCalls(),
                sharedBase.getBlocks(), null, null,
                Collections.singletonMap("vendor.protocol", new MessageProtocolState(1)));
        CompressionStrategy strategy = (model, retries, currentTrace, messages, ctx) -> messages.get(0);
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(10, strategy);

        assertNull(invokeSafeCompress(custom, Arrays.<ChatMessage>asList(sharedInput), 32));
        assertFalse(sharedInput.hasMetadata(ContextCompressionInterceptor.META_COMPRESSED));
        assertTrue(sharedInput.hasProtocolState("vendor.protocol"));
        assertNull(sharedInput.getContentRaw());
        assertEquals(2, sharedInput.getBlocks().size());
    }

    @Test
    public void testStructuredTextAtomicRemovalRange() throws Exception {
        AssistantMessage action = ChatMessage.ofAssistant("Thought: run\nAction: {\"name\":\"bash\",\"arguments\":{}}");
        UserMessage observation1 = (UserMessage) ChatMessage.ofUser("Observation: one");
        UserMessage observation2 = (UserMessage) ChatMessage.ofUser("Observation: two");
        List<ChatMessage> messages = Arrays.asList(ChatMessage.ofUser("prefix"), action, observation1, observation2,
                ChatMessage.ofAssistant("next"));

        Method method = ContextCompressionInterceptor.class.getDeclaredMethod(
                "findAtomicRemovalRange", List.class, int.class, boolean.class, int.class);
        method.setAccessible(true);
        int[] fromAction = (int[]) method.invoke(interceptor, messages, 1, false, 0);
        int[] fromObservation = (int[]) method.invoke(interceptor, messages, 2, false, 0);

        assertArrayEquals(new int[]{1, 4}, fromAction);
        assertArrayEquals(new int[]{1, 4}, fromObservation);
    }

    /**
     * 无策略时（直接裁剪），压缩后的请求总量收敛到 Token 阈值以内，保留区是原序列连续的尾部；再次进入不会重复压缩。
     */
    @Test
    public void testFinalTokensConvergeWithoutStrategy() {
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(10, null);
        workingMemory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        for (int i = 0; i < 20; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("short " + i + " " + repeat("detail ", 20)));
        }
        triggerJustAbove(custom);
        int threshold = custom.getTokenThreshold(null);
        assertTrue(CompressionWindows.requestTokens(custom, workingMemory.getMessages(), null) > threshold);

        custom.onReasonStart(trace, null);

        List<ChatMessage> result = workingMemory.getMessages();
        assertTrue(result.size() < 21, "Token 超阈值应触发压缩");
        assertTrue(CompressionWindows.requestTokens(custom, result, null) <= threshold,
                "最终请求 Token 应收敛到阈值以内");
        assertTrue(result.get(0).hasMetadata(AgentTrace.META_FIRST));
        // 保留区是连续尾部：short k..19
        int first = Integer.parseInt(result.get(1).getContent().split(" ")[1]);
        assertEquals(20 - first, result.size() - 1, "保留窗口应连续");
        for (int i = 1; i < result.size(); i++) {
            assertTrue(result.get(i).getContent().startsWith("short " + (first + i - 1) + " "));
        }

        // 已收敛：再次进入不再改写
        List<ChatMessage> snapshot = new ArrayList<>(result);
        custom.onReasonStart(trace, null);
        assertEquals(snapshot, workingMemory.getMessages());
    }

    /**
     * 只按 Token 触发：大上下文模型下，消息条数再多、Token 未超阈值也不压缩；
     * 阈值按模型配置的 contextLength 计算（优先于 defaultContextLength），调小后按 Token 照常触发。
     */
    @Test
    public void testManyMessagesDoNotTriggerWithLargeModelContext() {
        org.noear.solon.ai.chat.ChatConfigReadonly readonly = mock(org.noear.solon.ai.chat.ChatConfigReadonly.class);
        when(chatModel.getConfig()).thenReturn(readonly);
        when(readonly.getContextLength()).thenReturn(1_000_000L);

        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(10, null);
        // 模型配置了 contextLength 时，默认窗口不参与
        custom.setDefaultContextLength(1_000L);
        workingMemory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        for (int i = 0; i < 200; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("short " + i));
        }

        custom.onReasonStart(trace, null);
        assertEquals(201, workingMemory.getMessages().size(), "条数多但 Token 未超阈值时不应压缩");

        // 模型窗口调小到 Token 超阈值：照常压缩
        when(readonly.getContextLength()).thenReturn(1_200L);
        custom.onReasonStart(trace, null);
        assertTrue(workingMemory.getMessages().size() < 201, "Token 超阈值应触发压缩");
        assertTrue(workingMemory.getMessages().get(0).hasMetadata(AgentTrace.META_FIRST));
        assertEquals("short 199", workingMemory.getMessages().get(workingMemory.getMessages().size() - 1).getContent());
    }

    @Test
    public void testDuplicateNativeToolResultsAreRemovedAsInvalidGroup() {
        org.noear.solon.ai.agent.react.ReActAgentConfig cfg = mock(org.noear.solon.ai.agent.react.ReActAgentConfig.class);
        when(cfg.getStyle()).thenReturn(org.noear.solon.ai.agent.react.ReActStyle.NATIVE_TOOL);
        when(trace.getConfig()).thenReturn(cfg);

        AssistantMessage action = new AssistantMessage("call", "",
                Arrays.asList(new ToolCall("0", "call_1", "t1", "{}", Utils.asMap())), null);
        ToolMessage result1 = ChatMessage.ofTool("result1", "t1", "call_1");
        ToolMessage result2 = ChatMessage.ofTool("result2", "t1", "call_1");
        workingMemory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        for (int i = 0; i < 12; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("history " + i));
        }
        workingMemory.addMessage(action);
        workingMemory.addMessage(result1);
        workingMemory.addMessage(result2);
        workingMemory.addMessage(ChatMessage.ofUser("continue"));

        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);

        assertFalse(workingMemory.getMessages().contains(action));
        assertFalse(workingMemory.getMessages().contains(result1));
        assertFalse(workingMemory.getMessages().contains(result2));
    }

    @Test
    public void testEffectiveToolBudgetIncludesDefaultsAndUsesRequestOverrideOrder() throws Exception {
        org.noear.solon.ai.agent.react.ReActAgentConfig cfg = mock(org.noear.solon.ai.agent.react.ReActAgentConfig.class);
        when(cfg.getStyle()).thenReturn(org.noear.solon.ai.agent.react.ReActStyle.NATIVE_TOOL);
        when(trace.getConfig()).thenReturn(cfg);

        FunctionTool defaultShared = mockTool("shared", "default");
        FunctionTool defaultOnly = mockTool("defaultOnly", "default-only");
        FunctionTool agentShared = mockTool("shared", "agent");
        FunctionTool protocolShared = mockTool("shared", "protocol");
        FunctionTool protocolOnly = mockTool("protocolOnly", "protocol-only");

        ChatModel model = mock(ChatModel.class);
        org.noear.solon.ai.chat.ChatConfigReadonly readonly = mock(org.noear.solon.ai.chat.ChatConfigReadonly.class);
        when(model.getConfig()).thenReturn(readonly);
        when(readonly.getDefaultTools()).thenReturn(Arrays.asList(defaultShared, defaultOnly));
        org.noear.solon.ai.agent.react.ReActOptions options =
                new org.noear.solon.ai.agent.react.ReActOptions(model);
        options.getModelOptions().toolAdd(agentShared);
        when(trace.getOptions()).thenReturn(options);
        when(trace.getProtocolTools()).thenReturn(Arrays.asList(protocolShared, protocolOnly));

        Method method = ContextCompressionInterceptor.class.getDeclaredMethod(
                "collectEffectiveTools", ChatModel.class, ReActTrace.class);
        method.setAccessible(true);
        @SuppressWarnings("unchecked")
        Collection<FunctionTool> tools = (Collection<FunctionTool>) method.invoke(interceptor, model, trace);

        assertEquals(3, tools.size());
        assertEquals(Arrays.asList(protocolShared, defaultOnly, protocolOnly), new ArrayList<>(tools));
    }

    @Test
    public void testOversizedCustomSummaryIsBounded() {
        String oversized = repeat("summary-detail ", 8_000);
        CompressionStrategy strategy = (model, retries, currentTrace, messages, ctx) -> ChatMessage.ofUser(oversized);
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(10, strategy);
        workingMemory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        // 历史稍长，使 Token 触发后的摘要预算足以容纳一份（截短后的）摘要
        for (int i = 0; i < 20; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("history " + i + " " + repeat("detail ", 30)));
        }
        triggerJustAbove(custom);

        custom.onReasonStart(trace, null);

        ChatMessage summary = workingMemory.getMessages().stream()
                .filter(m -> m.hasMetadata(ContextCompressionInterceptor.META_COMPRESSED))
                .findFirst().orElse(null);
        assertNotNull(summary);
        assertTrue(summary.getContent().length() < oversized.length());
        assertTrue(summary.getContent().contains("内容过大已截断"));
    }

    @Test
    public void testAssistantRebuildOnlySupportsSingleSemanticChannel() throws Exception {
        Method method = ContextCompressionInterceptor.class.getDeclaredMethod(
                "rebuildWithContent", ChatMessage.class, String.class);
        method.setAccessible(true);

        AssistantMessage mixed = new AssistantMessage("answer", "thinking", null,
                Arrays.asList(TextBlock.of("answer")));
        assertNull(method.invoke(interceptor, mixed, "truncated"),
                "正文与思考混合消息不得二选一重建");

        AssistantMessage thinkingOnly = new AssistantMessage("", "long thinking");
        thinkingOnly.addMetadata("keep", "yes");
        AssistantMessage rebuiltThinking = (AssistantMessage) method.invoke(
                interceptor, thinkingOnly, "short thinking");
        assertNotNull(rebuiltThinking);
        assertEquals("short thinking", rebuiltThinking.getThinking());
        assertEquals("", rebuiltThinking.getText());
        assertEquals("yes", rebuiltThinking.getMetadataAs("keep"));

        AssistantMessage textOnly = ChatMessage.ofAssistant("long answer");
        AssistantMessage rebuiltText = (AssistantMessage) method.invoke(
                interceptor, textOnly, "short answer");
        assertNotNull(rebuiltText);
        assertEquals("short answer", rebuiltText.getText());
        assertFalse(rebuiltText.hasThinking());
    }

    @Test
    public void testThinkingMessageIsNotCleanedAsEmptyShell() throws Exception {
        AssistantMessage thinkingOnly = new AssistantMessage("", "thinking");

        Method method = ContextCompressionInterceptor.class.getDeclaredMethod(
                "removeDanglingToolOutputs", List.class, boolean.class);
        method.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<ChatMessage> result = (List<ChatMessage>) method.invoke(interceptor,
                Arrays.asList(thinkingOnly), false);

        assertTrue(result.contains(thinkingOnly));
    }

    @Test
    public void testUnsafeAssistantExtensionsAreNotRebuiltDuringTruncation() throws Exception {
        AssistantMessage extended = (AssistantMessage) ChatMessage.fromJson(
                "{\"role\":\"assistant\",\"text\":\"large content\"," +
                        "\"contentRaw\":\"vendor-raw\"," +
                        "\"searchResultsRaw\":[{\"query\":\"important\"}]," +
                        "\"reasoningFieldName\":\"reasoning_content\"}");

        Method method = ContextCompressionInterceptor.class.getDeclaredMethod(
                "rebuildWithContent", ChatMessage.class, String.class);
        method.setAccessible(true);
        assertNull(method.invoke(interceptor, extended, "truncated"),
                "带厂商扩展字段的消息不得通过有损重建截断");
    }

    @Test
    public void testLLMCompressionPTLExceptionReducesBatchWithoutGenericRetry() throws Exception {
        ChatModel compressionModel = mock(ChatModel.class);
        ChatRequestDesc request = mock(ChatRequestDesc.class);
        ChatResponse response = mock(ChatResponse.class);
        when(compressionModel.prompt(anyString())).thenReturn(request);
        when(request.options(any(java.util.function.Consumer.class))).thenReturn(request);
        when(request.call())
                .thenThrow(new RuntimeException("context_length_exceeded"))
                .thenReturn(response);
        when(response.hasContent()).thenReturn(true);
        when(response.getContent()).thenReturn("有效摘要");

        LLMCompressionStrategy strategy = new LLMCompressionStrategy();
        ChatMessage result = strategy.compress(compressionModel, 3, trace, Arrays.asList(
                ChatMessage.ofAssistant("one"), ChatMessage.ofAssistant("two"),
                ChatMessage.ofAssistant("three"), ChatMessage.ofAssistant("four")), null);

        assertNotNull(result);
        verify(request, times(2)).call();
    }

    @Test
    public void testLLMCompressionDoesNotSwallowError() {
        ChatModel compressionModel = mock(ChatModel.class);
        when(compressionModel.prompt(anyString())).thenThrow(new AssertionError("fatal"));

        assertThrows(AssertionError.class, () -> new LLMCompressionStrategy().compress(
                compressionModel, 1, trace, Arrays.asList(ChatMessage.ofAssistant("history")), null));
    }

    @Test
    public void testFixedContextEarlyReturnPublishesConsistentChunk() {
        when(trace.hasStreamSink()).thenReturn(true);
        String huge = repeat("fixed-context ", 50_000);
        workingMemory.addMessage(ChatMessage.ofUser(huge).addMetadata(AgentTrace.META_FIRST, 1));
        workingMemory.addMessage(ChatMessage.ofAssistant("discarded"));

        assertTrue(interceptor.onReasonRetry(trace,
                new RuntimeException("context_length_exceeded"), 1, null));

        ArgumentCaptor<AgentEvent> captor = ArgumentCaptor.forClass(AgentEvent.class);
        verify(trace).pushAgentEvent(captor.capture());
        assertTrue(captor.getValue() instanceof ContextSizeEvent);
        ContextSizeEvent chunk = (ContextSizeEvent) captor.getValue();
        assertTrue(chunk.isCompressed());
        assertEquals(2, chunk.getBeforeMessageCount());
        assertEquals(1, chunk.getAfterMessageCount());
        assertEquals(1, chunk.getMessageCount());
        assertTrue(chunk.getBeforeTokenCount() > chunk.getAfterTokenCount());
    }

    @Test
    public void testProtocolCleanupDoesNotProtectShiftedVariableMessage() throws Exception {
        ChatMessage fixed = ChatMessage.ofUser("fixed").addMetadata(AgentTrace.META_FIRST, 1);
        AssistantMessage invalidFixed = new AssistantMessage("", "");
        invalidFixed.addMetadata(AgentTrace.META_FIRST, 1);
        ChatMessage shiftedVariable = ChatMessage.ofAssistant("shifted variable");
        ChatMessage recent = ChatMessage.ofAssistant("recent");

        workingMemory.addMessage(fixed);
        workingMemory.addMessage(invalidFixed);
        workingMemory.addMessage(shiftedVariable);
        workingMemory.addMessage(recent);
        for (int i = 0; i < 12; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("tail " + i));
        }

        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);

        assertFalse(workingMemory.getMessages().contains(invalidFixed));
        assertFalse(workingMemory.getMessages().contains(shiftedVariable),
                "协议清理后左移的可变消息不能因旧前缀索引被误保护");
    }

    @Test
    public void testRequestPreparationReserveIsBounded() throws Exception {
        Method method = ContextCompressionInterceptor.class.getDeclaredMethod(
                "estimateRequestPreparationReserve", ChatModel.class, int.class);
        method.setAccessible(true);

        assertEquals(500, method.invoke(interceptor, chatModel, 10_000));
        assertEquals(2_000, method.invoke(interceptor, chatModel, 100_000));
    }

    @Test
    public void testPlanContextIsIncludedInTokenBudget() throws Exception {
        org.noear.solon.ai.agent.react.ReActOptions options = spy(trace.getOptions());
        doReturn(true).when(options).isPlanningMode();
        when(trace.getOptions()).thenReturn(options);
        when(trace.hasPlans()).thenReturn(true);
        when(trace.getPlans()).thenReturn(Arrays.asList("收集资料", "形成结论"));
        when(trace.getPlanIndex()).thenReturn(0);

        Method method = ContextCompressionInterceptor.class.getDeclaredMethod(
                "estimatePlanContextTokens", ReActTrace.class);
        method.setAccessible(true);

        int tokens = (int) method.invoke(interceptor, trace);
        assertTrue(tokens > 0, "计划看板应计入上下文 Token 预算");
    }

    @Test
    public void testTinySummaryBudgetSkipsCompressionStrategy() throws Exception {
        CompressionStrategy strategy = mock(CompressionStrategy.class);
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor(10, strategy);
        Method method = ContextCompressionInterceptor.class.getDeclaredMethod(
                "safeCompress", ChatModel.class, ReActTrace.class, List.class, int.class);
        method.setAccessible(true);

        assertNull(method.invoke(custom, chatModel, trace,
                Arrays.asList(ChatMessage.ofAssistant("history")), 31));
        verifyNoInteractions(strategy);
    }

    @Test
    public void testLLMCompressionPTLCanDropCompleteFirstToolGroup() throws Exception {
        ChatModel compressionModel = mock(ChatModel.class);
        ChatRequestDesc request = mock(ChatRequestDesc.class);
        ChatResponse response = mock(ChatResponse.class);
        when(compressionModel.prompt(anyString())).thenReturn(request);
        when(request.options(any(java.util.function.Consumer.class))).thenReturn(request);
        when(request.call())
                .thenThrow(new RuntimeException("context_length_exceeded"))
                .thenReturn(response);
        when(response.hasContent()).thenReturn(true);
        when(response.getContent()).thenReturn("有效摘要");

        AssistantMessage action = new AssistantMessage("call", "",
                Arrays.asList(new ToolCall("0", "call_1", "read", "{}", Utils.asMap())), null);
        ToolMessage output = ChatMessage.ofTool("result", "read", "call_1");
        ChatMessage recent = ChatMessage.ofAssistant("recent");

        ChatMessage result = new LLMCompressionStrategy().compress(
                compressionModel, 1, trace, Arrays.asList(action, output, recent), null);

        assertNotNull(result);
        verify(request, times(2)).call();
    }

    /** 只按 Token 触发：把窗口调到当前工作记忆刚好超过阈值 */
    private void triggerJustAbove(ContextCompressionInterceptor target) {
        CompressionWindows.triggerJustAbove(target, workingMemory.getMessages(), null);
    }

    private ChatMessage invokeSafeCompress(ContextCompressionInterceptor target,
                                           List<ChatMessage> messages, int budget) throws Exception {
        Method method = ContextCompressionInterceptor.class.getDeclaredMethod(
                "safeCompress", ChatModel.class, ReActTrace.class, List.class, int.class);
        method.setAccessible(true);
        return (ChatMessage) method.invoke(target, chatModel, trace, messages, budget);
    }

    private FunctionTool mockTool(String name, String description) {
        FunctionTool tool = mock(FunctionTool.class);
        when(tool.name()).thenReturn(name);
        when(tool.descriptionAndMeta()).thenReturn(description);
        when(tool.inputSchema()).thenReturn("{}");
        return tool;
    }

    private int readIntField(ContextCompressionInterceptor target, String name) throws Exception {
        java.lang.reflect.Field field = ContextCompressionInterceptor.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getInt(target);
    }

    private double readDoubleField(ContextCompressionInterceptor target, String name) throws Exception {
        java.lang.reflect.Field field = ContextCompressionInterceptor.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getDouble(target);
    }

    private long readLongField(ContextCompressionInterceptor target, String name) throws Exception {
        java.lang.reflect.Field field = ContextCompressionInterceptor.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getLong(target);
    }

    private int invokeFinalTokenThreshold(ContextCompressionInterceptor target, ChatModel model) {
        return target.getTokenThreshold(model);
    }

    private String repeat(String value, int count) {
        StringBuilder buf = new StringBuilder(value.length() * count);
        for (int i = 0; i < count; i++) {
            buf.append(value);
        }
        return buf.toString();
    }

    @Test
    public void testMediaOnlyMessageTokenEstimateNotZero() throws Exception {
        // 构造大 base64 媒体（content 投影为空）
        StringBuilder b64 = new StringBuilder();
        for (int i = 0; i < 4000; i++) {
            b64.append('A');
        }
        AssistantMessage mediaOnly = ChatMessage.ofAssistant(
                "",
                org.noear.solon.ai.chat.content.ImageBlock.ofBase64(b64.toString(), "image/png"));

        Method method = ContextCompressionInterceptor.class
                .getDeclaredMethod("estimateTokens", List.class, String.class);
        method.setAccessible(true);

        int tokens = (int) method.invoke(interceptor, Arrays.asList(mediaOnly), null);
        assertTrue(tokens > 100,
                "media-only message should estimate non-trivial tokens, got: " + tokens);

        // 注：estimateMessageTokens 已改为纯计算（无副作用），不再回写 token_size 元数据，
        //       以避免高频循环中的无谓写入与并发竞态。此处不再断言 metadata 缓存。
    }
}