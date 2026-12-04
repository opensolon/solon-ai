package features.ai.react.intercept;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.react.ReActAgentConfig;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.ReActStyle;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.react.intercept.compress.CompositeCompressionStrategy;
import org.noear.solon.ai.agent.react.intercept.compress.CompressionUtil;
import org.noear.solon.ai.agent.react.intercept.compress.HierarchicalCompressionStrategy;
import org.noear.solon.ai.agent.react.intercept.compress.KeyInfoExtractionStrategy;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.ChatRequestDesc;
import org.noear.solon.ai.chat.ChatResponse;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 复现 gitee IKZUUD：上下文压缩的几处结构性问题（只验证现状，不改产品代码）
 */
public class CompressionIssueIKZUUDTest {
    private static final String GOAL = "GOAL-UNLOCK-SECTION-A";

    private ReActTrace trace;
    private Prompt workingMemory;
    private ChatModel chatModel;
    private final Map<String, Object> extras = new HashMap<>();
    private final List<String> prompts = new ArrayList<>();
    private final List<String> replies = new ArrayList<>();

    @BeforeEach
    public void setUp() throws Exception {
        trace = mock(ReActTrace.class);
        workingMemory = Prompt.of();
        when(trace.getWorkingMemory()).thenReturn(workingMemory);
        when(trace.getAgentName()).thenReturn("TestAgent");

        ReActAgentConfig cfg = mock(ReActAgentConfig.class);
        when(cfg.getStyle()).thenReturn(ReActStyle.STRUCTURED_TEXT);
        when(trace.getConfig()).thenReturn(cfg);

        // extras 用真实 Map 承载，才能观察到跨轮滚动
        when(trace.getExtraAs(anyString())).thenAnswer(inv -> extras.get(inv.<String>getArgument(0)));
        when(trace.getExtra(anyString())).thenAnswer(inv -> extras.get(inv.<String>getArgument(0)));
        when(trace.getExtras()).thenReturn(extras);
        doAnswer(inv -> {
            extras.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(trace).setExtra(anyString(), any());

        chatModel = mock(ChatModel.class);
        when(trace.getOptions()).thenReturn(new ReActOptions(chatModel));

        // 记录每次摘要调用的 user 提示词；按调用序号返回预设回复
        when(chatModel.prompt(anyString())).thenAnswer(inv -> {
            prompts.add(inv.getArgument(0));
            String reply = replies.isEmpty() ? "R" + prompts.size() : replies.remove(0);
            ChatRequestDesc req = mock(ChatRequestDesc.class);
            when(req.options(any(Consumer.class))).thenReturn(req);
            ChatResponse resp = mock(ChatResponse.class);
            when(resp.hasContent()).thenReturn(true);
            when(resp.getContent()).thenReturn(reply);
            when(req.call()).thenReturn(resp);
            return req;
        });
    }

    private void addGoal() {
        workingMemory.addMessage(ChatMessage.ofUser(GOAL).addMetadata(AgentTrace.META_FIRST, 1));
    }

    private void addSteps(String tag, int n) {
        addSteps(tag, n, 20);
    }

    /** 每步带 padWords 个填充词：压缩只按 Token 触发，步骤需要有一定体量 */
    private void addSteps(String tag, int n, int padWords) {
        StringBuilder pad = new StringBuilder();
        for (int i = 0; i < padWords; i++) {
            pad.append(" detail").append(i);
        }
        for (int i = 0; i < n; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant(tag + "-step-" + i + pad));
        }
    }

    /** 只按 Token 触发：把窗口调到当前工作记忆刚好超过阈值 */
    private void triggerJustAbove(ContextCompressionInterceptor interceptor) {
        CompressionWindows.triggerJustAbove(interceptor, workingMemory.getMessages(), null);
    }

    /**
     * 3.1：摘要模型能看到本轮任务（作为只读锚点），主智能体工作记忆里仍保留原文
     */
    @Test
    public void summaryModelSeesOriginalGoal() {
        ContextCompressionInterceptor interceptor =
                new ContextCompressionInterceptor(6, new HierarchicalCompressionStrategy());
        addGoal();
        when(trace.getOriginalPrompt()).thenReturn(Prompt.of(workingMemory.getMessages().get(0)));
        addSteps("r1", 20);
        triggerJustAbove(interceptor);

        interceptor.onReasonStart(trace, null);

        assertEquals(1, prompts.size());
        assertTrue(prompts.get(0).contains(GOAL), "摘要模型的输入里有本轮任务");
        assertTrue(workingMemory.getMessages().stream().anyMatch(m -> GOAL.equals(m.getContent())),
                "主智能体的工作记忆仍保留原始任务（META_FIRST）");
    }

    /**
     * 3.3：单一层级策略滚动两轮，每次压缩只调用一次模型，上一代摘要只作为“之前的摘要”出现一次
     */
    @Test
    public void hierarchicalRollingDoesNotReinjectOldSummary() {
        ContextCompressionInterceptor interceptor =
                new ContextCompressionInterceptor(6, new HierarchicalCompressionStrategy());
        replies.add("HIER-R1");
        replies.add("HIER-R2");

        addGoal();
        addSteps("r1", 20);
        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);
        assertEquals(1, prompts.size());

        // 窗口不变，再追加 20 步后 Token 再次超过阈值
        addSteps("r2", 20);
        interceptor.onReasonStart(trace, null);
        assertEquals(2, prompts.size());
        assertEquals(1, count(prompts.get(1), "HIER-R1"), "上一代摘要只出现一次");
        assertEquals("HIER-R2", extras.get("agent:summary:hierarchical"));
    }

    /**
     * 没有自身滚动摘要时（中途换策略、从快照恢复后状态丢失），仍以工作记忆里的旧摘要为起点
     */
    @Test
    public void hierarchicalWithoutStoredSummaryStillUsesOldSummaryMessage() {
        ContextCompressionInterceptor interceptor =
                new ContextCompressionInterceptor(6, new HierarchicalCompressionStrategy());
        addGoal();
        workingMemory.addMessage(ChatMessage.ofUser("OLD-SUMMARY")
                .addMetadata(ContextCompressionInterceptor.META_COMPRESSED, 1));
        addSteps("r1", 20);
        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);
        assertEquals(1, prompts.size());
        assertTrue(prompts.get(0).contains("OLD-SUMMARY"));
    }

    /**
     * 用户自行组合 KeyInfo + Hierarchical 时：仍是两次调用，但层级摘要不再重复注入上一代结果
     */
    @Test
    public void compositeRollingDoesNotReinjectIntoHierarchical() {
        ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(6,
                new CompositeCompressionStrategy()
                        .addStrategy(new KeyInfoExtractionStrategy())
                        .addStrategy(new HierarchicalCompressionStrategy()));
        replies.add("KEYINFO-R1");
        replies.add("HIER-R1");
        replies.add("KEYINFO-R2");
        replies.add("HIER-R2");

        addGoal();
        addSteps("r1", 20);
        triggerJustAbove(interceptor);
        interceptor.onReasonStart(trace, null);
        assertEquals(2, prompts.size(), "一次压缩触发 2 次模型调用");

        // 窗口不变，再追加 20 步后 Token 再次超过阈值
        addSteps("r2", 20);
        interceptor.onReasonStart(trace, null);
        assertEquals(4, prompts.size());

        String keyInfoR2 = prompts.get(2);
        String hierR2 = prompts.get(3);
        // 层级摘要：上一代摘要只作为“之前的摘要”出现一次，KeyInfo 的上一代结果不再混入
        assertEquals(1, count(hierR2, "HIER-R1"));
        assertFalse(hierR2.contains("KEYINFO-R1"));
        // KeyInfo 没有跨轮状态，只能从上下文里的旧摘要延续信息
        assertTrue(keyInfoR2.contains("KEYINFO-R1"));
    }

    private static String structuredSummary(int findings) {
        StringBuilder sb = new StringBuilder();
        sb.append("## 1. Goal\n").append(GOAL).append('\n');
        sb.append("## 3. Findings\n");
        for (int i = 0; i < findings; i++) {
            sb.append("- verified: src/main/java/demo/Module").append(i).append(".java line ").append(i).append('\n');
        }
        sb.append("## 8. Immediate Next Action\nNEXT-ACTION-MARKER");
        return sb.toString();
    }

    /**
     * 3.2：默认限长提高到 2000 Token，常见结构化摘要不再被截
     */
    @Test
    public void defaultMaxSummaryLengthKeepsStructuredSummary() {
        String summary = structuredSummary(60);
        replies.add(summary);

        new HierarchicalCompressionStrategy().compress(chatModel, 1, trace,
                java.util.Collections.singletonList(ChatMessage.ofAssistant("A")), null);

        assertEquals(summary, extras.get("agent:summary:hierarchical"));
    }

    /**
     * 3.2：超长时保留头尾，“下一步”不丢；截断标记跟随语言
     */
    @Test
    public void oversizedSummaryKeepsHeadAndTail() {
        replies.add(structuredSummary(400));

        new HierarchicalCompressionStrategy().maxSummaryLength(300).compress(chatModel, 1, trace,
                java.util.Collections.singletonList(ChatMessage.ofAssistant("A")), null);

        String stored = (String) extras.get("agent:summary:hierarchical");
        assertTrue(CompressionUtil.countTokens(stored) <= 300);
        assertTrue(stored.contains(GOAL), "开头的目标保留");
        assertTrue(stored.endsWith("NEXT-ACTION-MARKER"), "结尾的下一步保留");
        assertFalse(stored.contains("...[Truncated]"));
    }

    /**
     * 3.2：拦截器分配的摘要预算更小时，策略存下的滚动摘要也按它收紧（与上下文里的一致），调用后预算清除
     */
    @Test
    public void interceptorBudgetCapsStoredSummary() {
        replies.add(structuredSummary(400));
        ContextCompressionInterceptor interceptor =
                new ContextCompressionInterceptor(6, new HierarchicalCompressionStrategy());
        interceptor.setDefaultContextLength(8_000);
        addGoal();
        // 8k 窗口（阈值 6000）：步骤足够大，使 Token 超过阈值；拦截器分给摘要的预算小于策略默认上限
        addSteps("r1", 20, 150);

        interceptor.onReasonStart(trace, null);

        String stored = (String) extras.get("agent:summary:hierarchical");
        String inContext = workingMemory.getMessages().stream()
                .filter(m -> m.hasMetadata(ContextCompressionInterceptor.META_COMPRESSED))
                .findFirst().get().getContent();
        assertTrue(stored.endsWith("NEXT-ACTION-MARKER"));
        // 按拦截器预算收紧，而不是策略默认上限
        assertTrue(CompressionUtil.countTokens(stored)
                < HierarchicalCompressionStrategy.DEFAULT_MAX_SUMMARY_LENGTH);
        assertTrue(inContext.endsWith(stored), "上下文里的摘要就是存下的滚动摘要，没有被拦截器再截一次");
        assertFalse(extras.containsKey(CompressionUtil.SUMMARY_BUDGET_KEY));
    }

    @Test
    public void oldDefaultLimitNoLongerCutsNextAction() {
        StringBuilder sb = new StringBuilder();
        sb.append("## 1. Goal\n").append(GOAL).append('\n');
        sb.append("## 3. Findings\n");
        for (int i = 0; i < 60; i++) {
            sb.append("- verified: src/main/java/demo/Module").append(i).append(".java line ").append(i).append('\n');
        }
        sb.append("## 8. Immediate Next Action\nNEXT-ACTION-MARKER");
        replies.add(sb.toString());

        new HierarchicalCompressionStrategy().compress(chatModel, 1, trace,
                java.util.Collections.singletonList(ChatMessage.ofAssistant("A")), null);

        // 旧默认 500 Token 会截掉这份摘要的“下一步”；现在完整保留
        assertEquals(sb.toString(), extras.get("agent:summary:hierarchical"));
    }

    private static int count(String text, String sub) {
        int n = 0;
        int idx = 0;
        while ((idx = text.indexOf(sub, idx)) >= 0) {
            n++;
            idx += sub.length();
        }
        return n;
    }
}
