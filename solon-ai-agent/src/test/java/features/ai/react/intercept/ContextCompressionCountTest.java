package features.ai.react.intercept;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.noear.solon.ai.agent.AgentEvent;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.react.ReActAgentConfig;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.ReActStyle;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.react.intercept.ContextSizeEvent;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.agent.team.TeamProtocol;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 上下文压缩计数（ReActTrace#getCompressionCount 与 ContextSizeEvent 快照）
 */
public class ContextCompressionCountTest {
    private static final RuntimeException PTL = new RuntimeException("context_length_exceeded");

    private ReActTrace trace;
    private ReActOptions options;
    private ReActAgentConfig config;
    private ContextCompressionInterceptor interceptor;

    @BeforeEach
    public void setUp() throws Exception {
        config = mock(ReActAgentConfig.class);
        when(config.getStyle()).thenReturn(ReActStyle.STRUCTURED_TEXT);
        options = new ReActOptions(mock(ChatModel.class));

        trace = new ReActTrace();
        invokeReset(trace, Prompt.of("goal"));
        invokePrepare(trace, config, options, InMemoryAgentSession.of("count"));

        // 只按 Token 触发（构造参数 maxMessages 不生效）：需要普通压缩的用例先用 triggerJustAbove 调小窗口
        interceptor = new ContextCompressionInterceptor(10, null);
    }

    @Test
    public void testNoCompressionKeepsZero() {
        fill(3);

        interceptor.onReasonStart(trace, null);

        assertEquals(0, trace.getCompressionCount());
    }

    @Test
    public void testNormalCompressionCountsOncePerChange() {
        fill(15);
        triggerJustAbove(trace);
        interceptor.onReasonStart(trace, null);
        assertEquals(1, trace.getCompressionCount());

        // 已收敛：再次进入不改写，不计数
        interceptor.onReasonStart(trace, null);
        assertEquals(1, trace.getCompressionCount());

        // 窗口不变，再追加 15 条后 Token 再次超限：再计一次
        fill(15);
        interceptor.onReasonStart(trace, null);
        assertEquals(2, trace.getCompressionCount());
    }

    @Test
    public void testSingleMessageTruncationCounts() {
        interceptor.setPerMessageCap(100);
        fill(1);
        trace.getWorkingMemory().addMessage(ChatMessage.ofAssistant(repeat("word ", 1_000)));

        interceptor.onReasonStart(trace, null);

        assertEquals(1, trace.getCompressionCount());
    }

    @Test
    public void testForcedCompressionCounts() {
        fill(15);

        assertTrue(interceptor.onReasonRetry(trace, PTL, 1, null));
        assertEquals(1, trace.getCompressionCount());

        assertTrue(interceptor.onReasonRetry(trace, PTL, 2, null));
        assertEquals(2, trace.getCompressionCount());
    }

    @Test
    public void testNonPtlRetryDoesNotCount() {
        fill(15);

        assertFalse(interceptor.onReasonRetry(trace, new RuntimeException("timeout"), 1, null));

        assertEquals(0, trace.getCompressionCount());
    }

    @Test
    public void testCountsWithoutStreamSink() {
        assertFalse(trace.hasStreamSink());
        fill(15);
        triggerJustAbove(trace);

        interceptor.onReasonStart(trace, null);

        assertEquals(1, trace.getCompressionCount());
    }

    @Test
    public void testEventSnapshotsCountsIncludingCurrent() {
        ReActTrace spied = spy(trace);
        doReturn(true).when(spied).hasStreamSink();
        doNothing().when(spied).pushAgentEvent(any());

        // 1) 未压缩
        fill(spied, 3);
        interceptor.onReasonStart(spied, null);
        // 2) 普通压缩（Token 超阈值）
        fill(spied, 15);
        triggerJustAbove(spied);
        interceptor.onReasonStart(spied, null);
        // 3) 强制压缩
        fill(spied, 15);
        interceptor.onReasonRetry(spied, PTL, 1, null);

        ArgumentCaptor<AgentEvent> captor = ArgumentCaptor.forClass(AgentEvent.class);
        verify(spied, times(3)).pushAgentEvent(captor.capture());
        List<AgentEvent> events = captor.getAllValues();

        ContextSizeEvent e1 = (ContextSizeEvent) events.get(0);
        assertFalse(e1.isCompressed());
        assertEquals(0, e1.getCompressionCount());

        ContextSizeEvent e2 = (ContextSizeEvent) events.get(1);
        assertTrue(e2.isCompressed());
        assertEquals(1, e2.getCompressionCount());

        ContextSizeEvent e3 = (ContextSizeEvent) events.get(2);
        assertTrue(e3.isCompressed());
        assertEquals(2, e3.getCompressionCount());

        // 事件是快照：之后的计数变化不影响已发出的事件
        assertEquals(1, e2.getCompressionCount());
    }

    @Test
    public void testResetClearsAndPrepareKeeps() throws Exception {
        fill(15);
        triggerJustAbove(trace);
        interceptor.onReasonStart(trace, null);
        fill(15);
        interceptor.onReasonRetry(trace, PTL, 1, null);
        assertEquals(2, trace.getCompressionCount());

        // 续流（HITL 恢复等）只走 prepare，沿用计数
        invokePrepare(trace, config, options, InMemoryAgentSession.of("count"));
        assertEquals(2, trace.getCompressionCount());

        // 新任务走 reset，清零
        invokeReset(trace, Prompt.of("next goal"));
        assertEquals(0, trace.getCompressionCount());
    }

    @Test
    public void testIncrementDirectly() {
        trace.incrementCompressionCount();
        trace.incrementCompressionCount();

        assertEquals(2, trace.getCompressionCount());
    }

    // ---------------- helpers ----------------

    /** 只按 Token 触发：把窗口调到当前工作记忆刚好超过阈值 */
    private void triggerJustAbove(ReActTrace target) {
        CompressionWindows.triggerJustAbove(interceptor, target.getWorkingMemory().getMessages(), null);
    }

    private void fill(int variableCount) {
        fill(trace, variableCount);
    }

    /** 工作记忆为空时先补初心链，再追加 variableCount 条可变消息 */
    private static void fill(ReActTrace trace, int variableCount) {
        Prompt memory = trace.getWorkingMemory();
        if (memory.getMessages().isEmpty()) {
            memory.addMessage(ChatMessage.ofSystem("system").addMetadata(AgentTrace.META_FIRST, 1));
            memory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        }
        int base = memory.getMessages().size();
        for (int i = 0; i < variableCount; i++) {
            memory.addMessage(ChatMessage.ofAssistant("step " + (base + i)));
        }
    }

    private static String repeat(String s, int times) {
        StringBuilder buf = new StringBuilder(s.length() * times);
        for (int i = 0; i < times; i++) {
            buf.append(s);
        }
        return buf.toString();
    }

    private static void invokeReset(ReActTrace trace, Prompt prompt) throws Exception {
        Method reset = ReActTrace.class.getDeclaredMethod("reset", Prompt.class);
        reset.setAccessible(true);
        reset.invoke(trace, prompt);
    }

    private static void invokePrepare(ReActTrace trace, ReActAgentConfig config, ReActOptions options,
                                      AgentSession session) throws Exception {
        Method prepare = ReActTrace.class.getDeclaredMethod("prepare",
                ReActAgentConfig.class, ReActOptions.class, AgentSession.class, TeamProtocol.class, String.class);
        prepare.setAccessible(true);
        prepare.invoke(trace, config, options, session, null, "CountAgent");
    }
}
