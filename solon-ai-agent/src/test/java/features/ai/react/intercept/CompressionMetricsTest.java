package features.ai.react.intercept;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.noear.solon.ai.agent.AgentEvent;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.react.ReActAgentConfig;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.ReActStyle;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.intercept.CompressionStrategy;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.react.intercept.ContextSizeEvent;
import org.noear.solon.ai.agent.react.intercept.compress.HierarchicalCompressionStrategy;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.ChatRequestDesc;
import org.noear.solon.ai.chat.ChatResponse;
import org.noear.solon.ai.chat.event.ChatEventDefault;
import org.noear.solon.ai.chat.event.ChatEventType;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 压缩指标（gitee IKZUUD）：触发原因、新摘要 Token、是否截断、是否缺必写节，经 ContextSizeEvent 输出，
 * 用于按真实会话评估阈值。
 */
public class CompressionMetricsTest {
    private ReActTrace trace;
    private Prompt workingMemory;
    private ChatModel chatModel;
    private String reply;

    @BeforeEach
    public void setUp() {
        trace = mock(ReActTrace.class);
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
        when(chatModel.prompt(anyString())).thenAnswer(inv -> {
            ChatRequestDesc req = mock(ChatRequestDesc.class);
            when(req.options(any(Consumer.class))).thenReturn(req);
            ChatResponse resp = mock(ChatResponse.class);
            when(resp.hasContent()).thenReturn(true);
            when(resp.getContent()).thenReturn(reply);
            when(req.stream()).thenReturn(Flux.just(ChatEventDefault.of(ChatEventType.RESPONSE_END).response(resp).build()));
            return req;
        });

        workingMemory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
    }

    private void addSteps(int n, String body) {
        for (int i = 0; i < n; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("step-" + i + " " + body));
        }
    }

    /** 每步正文（带一定体量，压缩只按 Token 触发） */
    private static String body() {
        StringBuilder sb = new StringBuilder("x");
        for (int i = 0; i < 20; i++) {
            sb.append(" detail").append(i);
        }
        return sb.toString();
    }

    /** 只按 Token 触发：把窗口调到当前工作记忆刚好超过阈值 */
    private ContextCompressionInterceptor triggerJustAbove(ContextCompressionInterceptor interceptor) {
        CompressionWindows.triggerJustAbove(interceptor, workingMemory.getMessages(), null);
        return interceptor;
    }

    private ContextSizeEvent lastEvent() {
        ArgumentCaptor<AgentEvent> captor = ArgumentCaptor.forClass(AgentEvent.class);
        verify(trace, atLeastOnce()).pushAgentEvent(captor.capture());
        List<AgentEvent> all = captor.getAllValues();
        return (ContextSizeEvent) all.get(all.size() - 1);
    }

    @Test
    public void notTriggeredReportsNone() {
        addSteps(3, "x");
        new ContextCompressionInterceptor(new HierarchicalCompressionStrategy()).onReasonStart(trace, null);
        ContextSizeEvent e = lastEvent();
        assertFalse(e.isCompressed());
        assertEquals(ContextSizeEvent.Trigger.NONE, e.getTrigger());
        assertEquals(0, e.getSummaryTokenCount());
    }

    /** 只按 Token 触发（不再有按条数的 MESSAGES 触发）：完整摘要的指标 */
    @Test
    public void completeSummaryByTokens() {
        reply = "1. **已确认的事实与决策**：无\n5. **当前断点**：在改 A\n6. **下一步**：跑测试";
        addSteps(20, body());
        triggerJustAbove(new ContextCompressionInterceptor(new HierarchicalCompressionStrategy())).onReasonStart(trace, null);
        ContextSizeEvent e = lastEvent();
        assertTrue(e.isCompressed());
        assertEquals(ContextSizeEvent.Trigger.TOKENS, e.getTrigger());
        assertTrue(e.getSummaryTokenCount() > 0);
        assertFalse(e.isSummaryTruncated());
        assertFalse(e.isSummaryIncomplete());
    }

    @Test
    public void missingSectionsAreReported() {
        reply = "just some prose without the required sections";
        addSteps(20, body());
        triggerJustAbove(new ContextCompressionInterceptor(new HierarchicalCompressionStrategy())).onReasonStart(trace, null);
        assertTrue(lastEvent().isCompressed());
        assertTrue(lastEvent().isSummaryIncomplete());
    }

    @Test
    public void englishHeadingsAreRecognizedCaseInsensitive() {
        assertTrue(HierarchicalCompressionStrategy.hasRequiredSections("## current position\nx\n## NEXT STEPS\ny"));
        assertTrue(HierarchicalCompressionStrategy.hasRequiredSections("**当前断点**：a\n**下一步**：b"));
        assertFalse(HierarchicalCompressionStrategy.hasRequiredSections("**当前断点**：a"));
        assertFalse(HierarchicalCompressionStrategy.hasRequiredSections(null));
    }

    @Test
    public void customInstructionIsNotChecked() {
        reply = "free form";
        addSteps(20, body());
        triggerJustAbove(new ContextCompressionInterceptor(new HierarchicalCompressionStrategy().systemInstruction("custom")))
                .onReasonStart(trace, null);
        assertTrue(lastEvent().isCompressed());
        assertTrue(lastEvent().getSummaryTokenCount() > 0);
        assertFalse(lastEvent().isSummaryIncomplete());
    }

    @Test
    public void strategyTruncationIsReported() {
        StringBuilder sb = new StringBuilder("**当前断点**：a\n");
        for (int i = 0; i < 500; i++) {
            sb.append("fact").append(i).append(' ');
        }
        sb.append("\n**下一步**：b");
        reply = sb.toString();
        addSteps(20, body());
        triggerJustAbove(new ContextCompressionInterceptor(new HierarchicalCompressionStrategy().maxSummaryLength(100)))
                .onReasonStart(trace, null);
        ContextSizeEvent e = lastEvent();
        assertTrue(e.isCompressed());
        assertTrue(e.isSummaryTruncated());
        // 首尾截断：两个必写节仍在
        assertFalse(e.isSummaryIncomplete());
    }

    @Test
    public void interceptorTruncationOfCustomStrategyIsReported() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3000; i++) {
            sb.append("word").append(i).append(' ');
        }
        String huge = sb.toString();
        CompressionStrategy custom = (m, r, t, msgs, ctx) -> ChatMessage.ofUser(huge);
        ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(custom);
        interceptor.setPerMessageCap(500);
        addSteps(20, body());
        triggerJustAbove(interceptor).onReasonStart(trace, null);
        ContextSizeEvent e = lastEvent();
        assertTrue(e.isCompressed());
        assertTrue(e.getSummaryTokenCount() > 0);
        assertTrue(e.isSummaryTruncated());
        assertFalse(e.isSummaryIncomplete(), "自定义策略不做模板检查");
    }

    @Test
    public void tokenAndForceTriggers() {
        reply = "**当前断点**：a\n**下一步**：b";
        ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(new HierarchicalCompressionStrategy());
        interceptor.setDefaultContextLength(8_000);
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            big.append("payload").append(i).append(' ');
        }
        addSteps(20, big.toString());
        interceptor.onReasonStart(trace, null);
        assertEquals(ContextSizeEvent.Trigger.TOKENS, lastEvent().getTrigger());

        interceptor.onReasonRetry(trace, new RuntimeException("context_length_exceeded"), 1, null);
        assertEquals(ContextSizeEvent.Trigger.FORCE, lastEvent().getTrigger());
    }

    @Test
    public void legacyConstructorDefaults() {
        ContextSizeEvent e = new ContextSizeEvent(trace, 1000, 1, 1, false, 0, 0, 0, 0);
        assertEquals(ContextSizeEvent.Trigger.NONE, e.getTrigger());
        assertEquals(0, e.getSummaryTokenCount());
        assertFalse(e.isSummaryTruncated());
        assertFalse(e.isSummaryIncomplete());
    }
}
