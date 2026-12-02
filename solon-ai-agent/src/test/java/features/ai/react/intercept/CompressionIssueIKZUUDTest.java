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
        for (int i = 0; i < n; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant(tag + "-step-" + i));
        }
    }

    /**
     * 3.1：摘要模型拿不到原始任务（主智能体工作记忆里仍保留）
     */
    @Test
    public void summaryModelNeverSeesOriginalGoal() {
        ContextCompressionInterceptor interceptor =
                new ContextCompressionInterceptor(6, new HierarchicalCompressionStrategy());
        addGoal();
        addSteps("r1", 20);

        interceptor.onReasonStart(trace, null);

        assertEquals(1, prompts.size());
        assertFalse(prompts.get(0).contains(GOAL), "摘要模型的输入里没有原始任务");
        assertTrue(workingMemory.getMessages().stream().anyMatch(m -> GOAL.equals(m.getContent())),
                "主智能体的工作记忆仍保留原始任务（META_FIRST）");
    }

    /**
     * 3.3：harness 默认组合一次压缩调用 2 次模型；第二轮时上一代摘要被重复喂给摘要模型
     */
    @Test
    public void defaultCompositeCallsTwiceAndReinjectsOldSummary() {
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
        interceptor.onReasonStart(trace, null);
        assertEquals(2, prompts.size(), "一次压缩触发 2 次模型调用");
        System.out.println("==== round1 hierarchical prompt ====\n" + prompts.get(1));
        System.out.println("==== round1 memory ====");
        workingMemory.getMessages().forEach(m -> System.out.println("  " + m.getContent().split("\n")[0]));

        addSteps("r2", 20);
        interceptor.onReasonStart(trace, null);
        assertEquals(4, prompts.size());

        String keyInfoR2 = prompts.get(2);
        String hierR2 = prompts.get(3);
        System.out.println("==== round2 keyinfo prompt ====\n" + keyInfoR2);
        System.out.println("==== round2 hierarchical prompt ====\n" + hierR2);

        // 层级摘要：上一代摘要既作为“之前的摘要”，又随旧压缩消息出现在“新过期历史”里
        assertEquals(2, count(hierR2, "HIER-R1"), "上一代层级摘要在第二轮输入中出现两次");
        assertTrue(hierR2.contains("KEYINFO-R1"), "上一代关键信息也被当作过期历史再喂一次");
        // 关键信息提取：把上一代两份摘要当原始历史再“提取”一遍
        assertTrue(keyInfoR2.contains("KEYINFO-R1") && keyInfoR2.contains("HIER-R1"));
    }

    /**
     * 3.2：maxSummaryLength 默认 500 Token，结构化摘要尾部的“下一步”被截掉
     */
    @Test
    public void defaultMaxSummaryLengthCutsTail() {
        StringBuilder sb = new StringBuilder();
        sb.append("## 1. Goal\n").append(GOAL).append('\n');
        sb.append("## 3. Findings\n");
        for (int i = 0; i < 60; i++) {
            sb.append("- verified: src/main/java/demo/Module").append(i).append(".java line ").append(i).append('\n');
        }
        sb.append("## 8. Immediate Next Action\nNEXT-ACTION-MARKER");
        replies.add(sb.toString());

        new HierarchicalCompressionStrategy().compress(chatModel, 1, trace,
                java.util.Collections.singletonList(ChatMessage.ofAssistant("A")));

        String stored = (String) extras.get("agent:summary:hierarchical");
        System.out.println("stored summary chars=" + stored.length() + ", original chars=" + sb.length());
        assertTrue(stored.endsWith("...[Truncated]"));
        assertFalse(stored.contains("NEXT-ACTION-MARKER"), "最后一段“下一步”被截掉");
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
