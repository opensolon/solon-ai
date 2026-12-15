package features.ai.react.intercept;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.noear.solon.Utils;
import org.noear.solon.ai.AiUsage;
import org.noear.solon.ai.agent.AgentEvent;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.react.intercept.CompressionStrategy;
import org.noear.solon.ai.agent.react.ReActAgentConfig;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.ReActStyle;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.intercept.CompressionContext;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.react.intercept.ContextSizeEvent;
import org.noear.solon.ai.agent.react.intercept.compress.CompressionUtil;
import org.noear.solon.ai.agent.react.intercept.compress.HierarchicalCompressionStrategy;
import org.noear.solon.ai.agent.trace.Metrics;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.ChatOptions;
import org.noear.solon.ai.chat.ChatRequestDesc;
import org.noear.solon.ai.chat.ChatResponse;
import org.noear.solon.ai.chat.event.ChatEventDefault;
import org.noear.solon.ai.chat.event.ChatEventType;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.SystemMessage;
import org.noear.solon.ai.chat.message.ToolMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.tool.ToolCall;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 摘要请求的用量入账：压缩也是模型调用，必须计入 {@link Metrics}（否则预算与看板少算），
 * 并经 {@link ContextSizeEvent#getSummaryUsage()} 透明化本次压缩的实际花费。
 */
public class CompressionUsageMetricsTest {
    private static final String COMPLETE = "## 1. facts\n- a\n## 5. 当前断点\n- x\n## 6. 下一步\n- y";

    /** 服务端上报的摘要用量 */
    private static final AiUsage USAGE = AiUsage.builder()
            .promptTokens(2000).completionTokens(100).totalTokens(2100)
            .cacheReadInputTokens(1500).build();

    private ReActTrace trace;
    private Prompt workingMemory;
    private ChatModel chatModel;
    private Metrics metrics;

    private String reply;
    private AiUsage reported;

    @BeforeEach
    public void setUp() {
        trace = mock(ReActTrace.class);
        metrics = new Metrics();
        when(trace.getMetrics()).thenReturn(metrics);

        workingMemory = Prompt.of();
        when(trace.getWorkingMemory()).thenReturn(workingMemory);
        when(trace.getAgentName()).thenReturn("T");
        when(trace.hasStreamSink()).thenReturn(true);
        ReActAgentConfig cfg = mock(ReActAgentConfig.class);
        when(cfg.getStyle()).thenReturn(ReActStyle.STRUCTURED_TEXT);
        when(trace.getConfig()).thenReturn(cfg);

        Map<String, Object> extras = new HashMap<>();
        when(trace.getExtras()).thenReturn(extras);
        when(trace.getExtra(anyString())).thenAnswer(inv -> extras.get(inv.<String>getArgument(0)));
        when(trace.getExtraAs(anyString())).thenAnswer(inv -> extras.get(inv.<String>getArgument(0)));
        doAnswer(inv -> {
            extras.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(trace).setExtra(anyString(), any());

        chatModel = mock(ChatModel.class);
        when(trace.getOptions()).thenReturn(new ReActOptions(chatModel));

        reply = COMPLETE;
        reported = USAGE;

        // 文本稿方式（prompt(String)）与整段对话方式（prompt(List)）都返回同一份用量
        when(chatModel.prompt(anyString())).thenAnswer(inv -> request());
        when(chatModel.prompt(anyList())).thenAnswer(inv -> request());

        workingMemory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
    }

    @SuppressWarnings("unchecked")
    private ChatRequestDesc request() throws Exception {
        ChatRequestDesc req = mock(ChatRequestDesc.class);
        when(req.options(any(Consumer.class))).thenReturn(req);
        ChatResponse resp = mock(ChatResponse.class);
        when(resp.hasContent()).thenReturn(reply != null && !reply.isEmpty());
        when(resp.getContent()).thenReturn(reply);
        when(resp.getUsage()).thenReturn(reported);
        when(req.stream()).thenReturn(Flux.just(ChatEventDefault.of(ChatEventType.RESPONSE_END).response(resp).build()));
        return req;
    }

    private void addSteps(int n, String body) {
        for (int i = 0; i < n; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("step-" + i + " " + body));
        }
    }

    private static String body() {
        StringBuilder sb = new StringBuilder("x");
        for (int i = 0; i < 20; i++) {
            sb.append(" detail").append(i);
        }
        return sb.toString();
    }

    private ContextSizeEvent lastEvent() {
        ArgumentCaptor<AgentEvent> captor = ArgumentCaptor.forClass(AgentEvent.class);
        verify(trace, atLeastOnce()).pushAgentEvent(captor.capture());
        List<AgentEvent> all = captor.getAllValues();
        return (ContextSizeEvent) all.get(all.size() - 1);
    }

    /** 文本稿方式（缺省）：摘要用量计入 trace 指标，并经事件给出本次增量 */
    @Test
    public void transcriptSummaryUsageIsAccounted() {
        addSteps(20, body());
        ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(new HierarchicalCompressionStrategy());
        CompressionWindows.triggerJustAbove(interceptor, workingMemory.getMessages(), null);
        interceptor.onReasonStart(trace, null);

        assertTrue(lastEvent().isCompressed());
        // 指标已入账（否则预算、看板都会少算）
        assertEquals(2100, metrics.getTotalTokens());
        assertEquals(2000, metrics.getPromptTokens());
        assertEquals(100, metrics.getCompletionTokens());
        assertEquals(1500, metrics.getCacheReadInputTokens());
        // 事件上的本次增量与指标一致
        Metrics usage = lastEvent().getSummaryUsage();
        assertNotNull(usage);
        assertEquals(2100, usage.getTotalTokens());
        assertEquals(75.0D, usage.getCacheRate(), 0.01D);
    }

    /** 整段对话方式：同样入账（该模式下输入是整段上下文，漏记影响更大） */
    @Test
    public void conversationModeUsageIsAccounted() {
        List<ChatMessage> messages = history(3, 10);
        CompressionContext context = new CompressionContext("SYS", messages, 2000, 32000, false);

        ChatMessage result = new HierarchicalCompressionStrategy().conversationMode(true)
                .compress(chatModel, 1, trace, messages.subList(1, 5), context);

        assertNotNull(result);
        assertEquals(2100, metrics.getTotalTokens());
        assertEquals(2000, metrics.getPromptTokens());
    }

    /** 服务端未上报用量：不记假账，事件上也不给增量 */
    @Test
    public void missingUsageIsNotInvented() {
        reported = null;
        addSteps(20, body());
        ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(new HierarchicalCompressionStrategy());
        CompressionWindows.triggerJustAbove(interceptor, workingMemory.getMessages(), null);
        interceptor.onReasonStart(trace, null);

        assertTrue(lastEvent().isCompressed());
        assertEquals(0, metrics.getTotalTokens());
        assertNull(lastEvent().getSummaryUsage());
    }

    /**
     * 事件上的用量只算摘要请求：压缩期间其它模型调用（如向量归档的 embedding）
     * 即便计入了主指标，也不能混进 summaryUsage。
     */
    @Test
    public void summaryUsageExcludesOtherCallsInSameCompression() {
        addSteps(20, body());

        // 用一个包了一层的策略：在 compress 里模拟“同一压缩期间的其它模型调用入账”
        CompressionStrategy inner = new HierarchicalCompressionStrategy();
        CompressionStrategy mixed = new CompressionStrategy() {
            @Override
            public ChatMessage compress(ChatModel chatModel, int maxRetries, ReActTrace trace,
                                        List<ChatMessage> messagesToCompress, CompressionContext context) {
                ChatMessage result = inner.compress(chatModel, maxRetries, trace, messagesToCompress, context);
                // 非摘要调用（例如向量归档）：直接进主指标，不经 addCompressionUsage
                metrics.addUsage(AiUsage.builder().promptTokens(999).totalTokens(999).build());
                return result;
            }
        };

        ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(mixed);
        CompressionWindows.triggerJustAbove(interceptor, workingMemory.getMessages(), null);
        interceptor.onReasonStart(trace, null);

        // 主指标含全部调用（计费口径）
        assertEquals(2100 + 999, metrics.getTotalTokens());
        // 但事件只反映摘要请求
        Metrics usage = lastEvent().getSummaryUsage();
        assertNotNull(usage);
        assertEquals(2100, usage.getTotalTokens());
        assertEquals(2000, usage.getPromptTokens());
    }

    /** 累加器在压缩结束后清理，不会污染后续压缩 */
    @Test
    public void summaryUsageAccumulatorIsClearedAfterCompression() {
        addSteps(20, body());
        ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(new HierarchicalCompressionStrategy());
        CompressionWindows.triggerJustAbove(interceptor, workingMemory.getMessages(), null);
        interceptor.onReasonStart(trace, null);

        assertNull(trace.getExtra(CompressionUtil.SUMMARY_USAGE_KEY), "压缩结束后应移除累加器");
    }

    /** 一次压缩的多次摘要调用都记（PTL 两段式降级） */
    @Test
    public void everyCallIsCountedOnce() {
        addSteps(20, body());
        ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(new HierarchicalCompressionStrategy());
        CompressionWindows.triggerJustAbove(interceptor, workingMemory.getMessages(), null);
        interceptor.onReasonStart(trace, null);
        interceptor.onReasonStart(trace, null);

        // 第二次未触发压缩，指标不应重复累加（每次压缩一次调用）
        assertEquals(2100, metrics.getTotalTokens());
        assertNull(lastEvent().getSummaryUsage(), "未触发压缩的出口没有摘要用量");
    }

    /** 摘要请求的消息：系统提示 + 原始消息 + 指令（整段对话方式的前缀复用不受入账影响） */
    @Test
    public void conversationModeStillSendsSamePrefix() {
        List<ChatMessage> messages = history(3, 10);
        new HierarchicalCompressionStrategy().conversationMode(true)
                .compress(chatModel, 1, trace, messages.subList(1, 5),
                        new CompressionContext("SYS", messages, 2000, 32000, false));

        ArgumentCaptor<List<ChatMessage>> captor = ArgumentCaptor.forClass(List.class);
        verify(chatModel).prompt(captor.capture());
        List<ChatMessage> sent = captor.getValue();
        assertTrue(sent.get(0) instanceof SystemMessage);
        for (int i = 0; i < messages.size(); i++) {
            assertSame(messages.get(i), sent.get(i + 1));
        }
    }

    private static List<ChatMessage> history(int groups, int payloadWords) {
        List<ChatMessage> list = new ArrayList<>();
        list.add(ChatMessage.ofUser("task: write docs").addMetadata(AgentTrace.META_FIRST, 1));
        for (int i = 0; i < groups; i++) {
            List<ToolCall> calls = new ArrayList<>();
            calls.add(new ToolCall("0", "c" + i, "read", "{}", Utils.asMap()));
            list.add(new AssistantMessage("read " + i, "", calls, null));
            list.add(ChatMessage.ofTool("FILE-" + i + "-HEAD " + words(payloadWords) + " FILE-" + i + "-TAIL",
                    "read", "c" + i));
        }
        return list;
    }

    private static String words(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append("word").append(i).append(' ');
        }
        return sb.toString();
    }
}
