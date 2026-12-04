package features.ai.react.intercept;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.react.ReActAgentConfig;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.ReActStyle;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.intercept.CompressionStrategy;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 压缩频率：Token 维度触发后，压缩结果应低于触发阈值，留出增长空间（gitee IKZUUD）。
 * <p>否则压缩后总量贴着阈值，下一两轮就再次触发，摘要被反复改写。</p>
 */
public class CompressionFrequencyTest {
    private static final int TURNS = 120;

    /** 模拟一段长任务，返回每次压缩发生的轮次 */
    private List<Integer> run(long contextLength, int summaryWords, Double tokenTargetRatio) {
        int[] calls = {0};
        CompressionStrategy strategy = (m, r, t, msgs, ctx) -> {
            calls[0]++;
            return ChatMessage.ofUser("summary-" + calls[0] + " " + repeat("word ", summaryWords));
        };
        ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(strategy);
        interceptor.setDefaultContextLength(contextLength);
        if (tokenTargetRatio != null) {
            interceptor.setTokenTargetRatio(tokenTargetRatio);
        }

        Prompt memory = Prompt.of();
        memory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        ReActTrace trace = mock(ReActTrace.class);
        when(trace.getWorkingMemory()).thenReturn(memory);
        when(trace.getAgentName()).thenReturn("T");
        ReActAgentConfig cfg = mock(ReActAgentConfig.class);
        when(cfg.getStyle()).thenReturn(ReActStyle.STRUCTURED_TEXT);
        when(trace.getConfig()).thenReturn(cfg);
        when(trace.getOptions()).thenReturn(new ReActOptions(mock(ChatModel.class)));

        List<Integer> turns = new ArrayList<>();
        for (int turn = 0; turn < TURNS; turn++) {
            // 每轮：一条思考 + 一条约 600 Token 的观察
            memory.addMessage(ChatMessage.ofAssistant("Thought: t" + turn + "\nAction: read"));
            memory.addMessage(ChatMessage.ofUser("Observation: " + repeat("word ", 600)));
            int before = calls[0];
            interceptor.onReasonStart(trace, null);
            if (calls[0] > before) {
                turns.add(turn);
            }
        }
        return turns;
    }

    private static int minGap(List<Integer> turns) {
        int min = Integer.MAX_VALUE;
        for (int i = 1; i < turns.size(); i++) {
            min = Math.min(min, turns.get(i) - turns.get(i - 1));
        }
        return min;
    }

    /** 不抖动的判据：相邻两次压缩至少间隔这么多轮 */
    private static final int MIN_GAP = 5;

    @Test
    public void smallContextLongSummaryDoesNotThrash() {
        // 32k 上下文 + 长摘要：旧行为每 2~3 轮压缩一次
        List<Integer> turns = run(32_000, 1500, null);
        assertTrue(turns.size() >= 3, "应发生多次压缩: " + turns);
        assertTrue(minGap(turns) >= MIN_GAP, "压缩间隔过短（抖动）: " + turns);
    }

    @Test
    public void smallContextShortSummaryDoesNotThrash() {
        List<Integer> turns = run(32_000, 20, null);
        assertTrue(turns.size() >= 3, "应发生多次压缩: " + turns);
        assertTrue(minGap(turns) >= MIN_GAP, "压缩间隔过短（抖动）: " + turns);
    }

    @Test
    public void ratioOneKeepsOldBehaviorAndThrashes() {
        // 故障注入：关掉滞后（1.0 = 旧行为），上面两个用例的判据必须能识别出抖动
        List<Integer> turns = run(32_000, 1500, 1.0);
        assertTrue(minGap(turns) < MIN_GAP, "1.0 应复现旧的频繁压缩: " + turns);
    }

    @Test
    public void largeContextIsNotWorse() {
        // 较大上下文：Token 目标比例不应让压缩更频繁（只按 Token 触发，窗口要小到 120 轮内确实触发）
        List<Integer> base = run(64_000, 400, 1.0);
        List<Integer> now = run(64_000, 400, null);
        assertFalse(base.isEmpty(), "应发生压缩: " + base);
        assertTrue(minGap(now) >= minGap(base), "base=" + base + " now=" + now);
        assertTrue(now.size() <= base.size(), "base=" + base + " now=" + now);
    }

    /**
     * 默认比例（0.3，参照 deepseek-harness 只留近期一小部分原文）比旧默认 0.7 压缩次数更少、间隔更长：
     * 每次压缩都会改写摘要、使之后的缓存失效（gitee IL057J）。
     */
    @Test
    public void defaultRatioCompressesLessOftenThanOldDefault() {
        assertEquals(0.3D, ContextCompressionInterceptor.TOKEN_TARGET_RATIO_DEFAULT, 1e-9);
        List<Integer> old = run(32_000, 400, 0.7);
        List<Integer> now = run(32_000, 400, null);
        assertTrue(old.size() >= 3, "旧默认应多次压缩: " + old);
        assertTrue(now.size() < old.size(), "old=" + old + " now=" + now);
        assertTrue(minGap(now) > minGap(old), "old=" + old + " now=" + now);
    }

    @Test
    public void invalidRatioRejected() {
        ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor();
        assertThrows(IllegalArgumentException.class, () -> interceptor.setTokenTargetRatio(0));
        assertThrows(IllegalArgumentException.class, () -> interceptor.setTokenTargetRatio(1.01));
        assertThrows(IllegalArgumentException.class, () -> interceptor.setTokenTargetRatio(Double.NaN));
        assertDoesNotThrow(() -> interceptor.setTokenTargetRatio(1.0));
    }

    private static String repeat(String s, int n) {
        StringBuilder b = new StringBuilder(s.length() * n);
        for (int i = 0; i < n; i++) {
            b.append(s);
        }
        return b.toString();
    }
}
