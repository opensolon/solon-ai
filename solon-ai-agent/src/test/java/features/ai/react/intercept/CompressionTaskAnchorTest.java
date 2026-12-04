package features.ai.react.intercept;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.react.ReActAgentConfig;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.ReActStyle;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.react.intercept.compress.CompressionUtil;
import org.noear.solon.ai.agent.react.intercept.compress.HierarchicalCompressionStrategy;
import org.noear.solon.ai.agent.react.intercept.compress.KeyInfoExtractionStrategy;
import org.noear.solon.ai.agent.react.intercept.compress.LLMCompressionStrategy;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.ChatRequestDesc;
import org.noear.solon.ai.chat.ChatResponse;
import org.noear.solon.ai.chat.content.ImageBlock;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 任务锚点（gitee IKZUUD 3.1）：摘要模型能看到本轮任务，但看不到整段会话历史；取不到任务时输入保持原样
 */
public class CompressionTaskAnchorTest {
    private ReActTrace trace;
    private Prompt workingMemory;
    private ChatModel chatModel;
    private final List<String> prompts = new ArrayList<>();

    @BeforeEach
    public void setUp() throws Exception {
        trace = mock(ReActTrace.class);
        workingMemory = Prompt.of();
        when(trace.getWorkingMemory()).thenReturn(workingMemory);
        when(trace.getAgentName()).thenReturn("T");
        ReActAgentConfig cfg = mock(ReActAgentConfig.class);
        when(cfg.getStyle()).thenReturn(ReActStyle.STRUCTURED_TEXT);
        when(trace.getConfig()).thenReturn(cfg);
        chatModel = mock(ChatModel.class);
        when(trace.getOptions()).thenReturn(new ReActOptions(chatModel));
        when(chatModel.prompt(anyString())).thenAnswer(inv -> {
            prompts.add(inv.getArgument(0));
            ChatRequestDesc req = mock(ChatRequestDesc.class);
            when(req.options(any(Consumer.class))).thenReturn(req);
            ChatResponse resp = mock(ChatResponse.class);
            when(resp.hasContent()).thenReturn(true);
            when(resp.getContent()).thenReturn("S" + prompts.size());
            when(req.call()).thenReturn(resp);
            return req;
        });
    }

    private ChatMessage first(String text, String runId) {
        ChatMessage m = ChatMessage.ofUser(text).addMetadata(AgentTrace.META_FIRST, 1);
        if (runId != null) {
            m.addMetadata(AgentTrace.META_RUN_ID, runId);
        }
        return m;
    }

    private List<ChatMessage> steps(int n) {
        List<ChatMessage> list = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            list.add(ChatMessage.ofAssistant("step-" + i));
        }
        return list;
    }

    private static String pad(int words) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < words; i++) {
            sb.append("detail").append(i).append(' ');
        }
        return sb.toString();
    }

    @Test
    public void hierarchicalSeesCurrentTaskFromOriginalPrompt() {
        ChatMessage goal = first("UNLOCK-SECTION-A in program A", "run-1");
        when(trace.getOriginalPrompt()).thenReturn(Prompt.of(goal));
        when(trace.getRunId()).thenReturn("run-1");
        workingMemory.addMessage(goal);
        // 每步带一定体量：压缩只按 Token 触发，窗口调到刚好超过阈值
        for (int i = 0; i < 20; i++) {
            workingMemory.addMessage(ChatMessage.ofAssistant("step-" + i + " " + pad(20)));
        }

        ContextCompressionInterceptor interceptor =
                new ContextCompressionInterceptor(6, new HierarchicalCompressionStrategy());
        CompressionWindows.triggerJustAbove(interceptor, workingMemory.getMessages(), null);
        interceptor.onReasonStart(trace, null);

        assertEquals(1, prompts.size());
        String prompt = prompts.get(0);
        assertTrue(prompt.startsWith("### Agent 当前任务"), prompt);
        assertTrue(prompt.contains("UNLOCK-SECTION-A in program A"));
        // 原有输入结构保持不变，只在前面加一段
        assertTrue(prompt.contains("### 旧的摘要内容"));
        assertTrue(prompt.indexOf("UNLOCK-SECTION-A") < prompt.indexOf("### 旧的摘要内容"));
    }

    @Test
    public void fallsBackToCurrentRunMessagesAndSkipsAssistantReplies() {
        when(trace.getRunId()).thenReturn("run-2");
        workingMemory.addMessage(first("OLD-HISTORY-REQUEST about something else", "run-1"));
        workingMemory.addMessage(ChatMessage.ofAssistant("old answer").addMetadata(AgentTrace.META_FIRST, 1));
        workingMemory.addMessage(first("CURRENT-TASK: refactor the payment module", "run-2"));

        String anchor = CompressionUtil.taskAnchor(trace, 1000);
        assertTrue(anchor.contains("CURRENT-TASK"));
        // 之前的用户请求可以带上（标明来源），助手回复不带
        assertTrue(anchor.contains("（之前的请求）OLD-HISTORY-REQUEST"), anchor);
        assertFalse(anchor.contains("old answer"));
        assertTrue(anchor.indexOf("OLD-HISTORY-REQUEST") < anchor.indexOf("CURRENT-TASK"));
    }

    @Test
    public void addsRecentRequestsNewestFirstWithinLimit() {
        ChatMessage current = first("继续", "run-9");
        when(trace.getOriginalPrompt()).thenReturn(Prompt.of(current));
        when(trace.getRunId()).thenReturn("run-9");
        for (int i = 1; i <= 5; i++) {
            workingMemory.addMessage(first("EARLIER-REQUEST-" + i, "run-" + i));
            workingMemory.addMessage(ChatMessage.ofAssistant("ok").addMetadata(AgentTrace.META_FIRST, 1));
        }
        workingMemory.addMessage(current);

        String anchor = CompressionUtil.taskAnchor(trace, 1000);
        assertTrue(anchor.contains("继续"));
        // 最多 3 条，取最近的，按时间顺序排在本轮任务前
        assertFalse(anchor.contains("EARLIER-REQUEST-1"), anchor);
        assertFalse(anchor.contains("EARLIER-REQUEST-2"), anchor);
        int i3 = anchor.indexOf("EARLIER-REQUEST-3");
        int i4 = anchor.indexOf("EARLIER-REQUEST-4");
        int i5 = anchor.indexOf("EARLIER-REQUEST-5");
        assertTrue(i3 >= 0 && i3 < i4 && i4 < i5 && i5 < anchor.indexOf("继续"), anchor);
    }

    @Test
    public void currentTaskTakesBudgetFirstAndTotalStaysWithinLimit() {
        StringBuilder big = new StringBuilder("CURRENT-HEAD ");
        for (int i = 0; i < 400; i++) {
            big.append("word").append(i).append(' ');
        }
        ChatMessage current = first(big.toString(), "run-2");
        when(trace.getOriginalPrompt()).thenReturn(Prompt.of(current));
        StringBuilder prev = new StringBuilder("PREV-HEAD ");
        for (int i = 0; i < 400; i++) {
            prev.append("item").append(i).append(' ');
        }
        workingMemory.addMessage(first(prev.toString(), "run-1"));
        workingMemory.addMessage(current);

        String bare = CompressionUtil.taskAnchor(trace, 300);
        // 本轮任务已占满预算：不再附上之前的请求
        assertTrue(bare.contains("CURRENT-HEAD"));
        assertFalse(bare.contains("PREV-HEAD"), bare);

        String wide = CompressionUtil.taskAnchor(trace, 3000);
        assertTrue(wide.contains("PREV-HEAD"));
        // 之前的请求按剩余预算截断，整体不超上限（另加锚点说明）
        String tight = CompressionUtil.taskAnchor(trace, 1200);
        assertTrue(CompressionUtil.countTokens(tight) < 1200 + 80, "tokens=" + CompressionUtil.countTokens(tight));
    }

    @Test
    public void longTaskIsTruncatedAndMediaHasNoPayload() {
        StringBuilder sb = new StringBuilder("TASK-HEAD ");
        for (int i = 0; i < 3000; i++) {
            sb.append("detail").append(i).append(' ');
        }
        sb.append("TASK-TAIL");
        ChatMessage current = ChatMessage.ofUser(sb.toString(),
                ImageBlock.ofBase64("QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo=", "image/png"));
        when(trace.getOriginalPrompt()).thenReturn(Prompt.of(current));

        String anchor = CompressionUtil.taskAnchor(trace, 200);
        assertTrue(CompressionUtil.countTokens(anchor) < 200 + 80, "任务原文截到上限（另加锚点说明）");
        assertTrue(anchor.contains("TASK-HEAD"));
        assertTrue(anchor.contains("[Attached image/png"), "附件只留说明");
        assertFalse(anchor.contains("QUJDREVG"), "不带 base64");
    }

    @Test
    public void noTaskMeansInputUnchanged() {
        // 取不到任务（直接调用策略、mock trace）时输入与原来一致
        assertEquals("", CompressionUtil.taskAnchor(trace, 1000));
        assertEquals("", CompressionUtil.taskAnchor(null, 1000));
        new HierarchicalCompressionStrategy().compress(chatModel, 1, trace, steps(2), null);
        assertTrue(prompts.get(0).startsWith("### 旧的摘要内容"));
    }

    @Test
    public void anchorCanBeDisabledAndWorksWithCustomInstruction() {
        when(trace.getOriginalPrompt()).thenReturn(Prompt.of(first("MY-TASK", null)));

        new HierarchicalCompressionStrategy().taskAnchor(false).compress(chatModel, 1, trace, steps(2), null);
        assertFalse(prompts.get(0).contains("MY-TASK"));

        new HierarchicalCompressionStrategy().systemInstruction("custom").compress(chatModel, 1, trace, steps(2), null);
        assertTrue(prompts.get(1).contains("MY-TASK"));

        new KeyInfoExtractionStrategy().taskAnchor(false).compress(chatModel, 1, trace, steps(2), null);
        assertFalse(prompts.get(2).contains("MY-TASK"));

        new LLMCompressionStrategy().taskAnchor(false).compress(chatModel, 1, trace, steps(2), null);
        assertFalse(prompts.get(3).contains("MY-TASK"));
    }

    @Test
    public void keyInfoAndLlmGetAnchorAndSeparatePreviousSummary() {
        when(trace.getOriginalPrompt()).thenReturn(Prompt.of(first("MY-TASK", null)));
        List<ChatMessage> input = new ArrayList<>();
        input.add(ChatMessage.ofUser("--- [已确认的关键信息] ---\nOLD-KEYINFO")
                .addMetadata(ContextCompressionInterceptor.META_COMPRESSED, 1));
        input.addAll(steps(3));

        new KeyInfoExtractionStrategy().compress(chatModel, 1, trace, input, null);
        new LLMCompressionStrategy().compress(chatModel, 1, trace, input, null);

        for (String p : prompts) {
            int anchor = p.indexOf("MY-TASK");
            int previous = p.indexOf("### 之前的摘要");
            int history = p.indexOf("step-0");
            assertTrue(anchor >= 0 && previous > anchor && history > previous, p);
            assertTrue(p.indexOf("OLD-KEYINFO") < history, "旧摘要不混在新历史里");
            assertFalse(p.contains("USER: --- [已确认的关键信息]"), "旧摘要不再按普通消息格式化");
        }
    }

    @Test
    public void keyInfoWithOnlyPreviousSummaryStillCarriesIt() {
        List<ChatMessage> input = Collections.singletonList(
                ChatMessage.ofUser("OLD-ONLY").addMetadata(ContextCompressionInterceptor.META_COMPRESSED, 1));
        new KeyInfoExtractionStrategy().compress(chatModel, 1, trace, input, null);
        assertEquals(1, prompts.size());
        assertTrue(prompts.get(0).contains("OLD-ONLY"));
    }

    @Test
    public void ptlSplitCallsBothCarryAnchor() throws Exception {
        when(trace.getOriginalPrompt()).thenReturn(Prompt.of(first("MY-TASK", null)));
        ChatRequestDesc request = mock(ChatRequestDesc.class);
        when(request.options(any(Consumer.class))).thenReturn(request);
        ChatResponse ok = mock(ChatResponse.class);
        when(ok.hasContent()).thenReturn(true);
        when(ok.getContent()).thenReturn("S");
        when(request.call()).thenThrow(new RuntimeException("context_length_exceeded"))
                .thenReturn(ok).thenReturn(ok);
        ChatModel model = mock(ChatModel.class);
        List<String> seen = new ArrayList<>();
        when(model.prompt(anyString())).thenAnswer(inv -> {
            seen.add(inv.getArgument(0));
            return request;
        });

        new HierarchicalCompressionStrategy().compress(model, 1, trace,
                Arrays.asList(ChatMessage.ofAssistant("A"), ChatMessage.ofAssistant("B")), null);

        assertEquals(3, seen.size());
        for (String p : seen) {
            assertTrue(p.contains("MY-TASK"));
        }
    }
}
