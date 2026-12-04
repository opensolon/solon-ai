package features.ai.react.intercept;

import org.junit.jupiter.api.Test;
import org.noear.solon.Utils;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.i18n.AgentI18n;
import org.noear.solon.ai.agent.i18n.AgentI18nKeys;
import org.noear.solon.ai.agent.react.ReActAgentConfig;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.ReActStyle;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.intercept.CompressionContext;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.react.intercept.compress.CompositeCompressionStrategy;
import org.noear.solon.ai.agent.react.intercept.compress.CompressionUtil;
import org.noear.solon.ai.agent.react.intercept.compress.HierarchicalCompressionStrategy;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.ChatOptions;
import org.noear.solon.ai.chat.ChatRequestDesc;
import org.noear.solon.ai.chat.ChatResponse;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.SystemMessage;
import org.noear.solon.ai.chat.message.ToolMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.FunctionToolDesc;
import org.noear.solon.ai.chat.tool.ToolCall;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 层级摘要的整段对话模式（gitee IKZUUD 后续）：沿用推理请求前缀追加摘要指令，放不下截短较早工具输出，
 * 未按要求作答提醒一次，仍不行回退文本稿方式。
 */
public class CompressionConversationModeTest {

    static final String COMPLETE = "## 1. facts\n- a\n## 5. 当前断点\n- x\n## 6. 下一步\n- y";

    /** 记录模型收到的请求 */
    static class FakeModel {
        final ChatModel model = mock(ChatModel.class);
        final List<List<ChatMessage>> conversations = new ArrayList<>();
        final List<ChatOptions> conversationOptions = new ArrayList<>();
        final List<String> transcripts = new ArrayList<>();
        final List<Object> replies = new ArrayList<>();
        int next;

        @SuppressWarnings("unchecked")
        FakeModel(Object... replies) {
            this.replies.addAll(Arrays.asList(replies));
            when(model.prompt(anyList())).thenAnswer(inv -> {
                conversations.add(new ArrayList<>(inv.getArgument(0)));
                return request(true);
            });
            when(model.prompt(anyString())).thenAnswer(inv -> {
                transcripts.add(inv.getArgument(0));
                return request(false);
            });
        }

        @SuppressWarnings("unchecked")
        private ChatRequestDesc request(boolean conversation) throws Exception {
            ChatRequestDesc req = mock(ChatRequestDesc.class);
            when(req.options(any(Consumer.class))).thenAnswer(inv -> {
                if (conversation) {
                    ChatOptions o = ChatOptions.of();
                    ((Consumer<ChatOptions>) inv.getArgument(0)).accept(o);
                    conversationOptions.add(o);
                }
                return req;
            });
            when(req.call()).thenAnswer(inv -> {
                Object r = next < replies.size() ? replies.get(next) : "transcript-summary";
                next++;
                if (r instanceof Throwable) {
                    throw (Throwable) r;
                }
                ChatResponse resp = mock(ChatResponse.class);
                when(resp.hasContent()).thenReturn(r != null && !((String) r).isEmpty());
                when(resp.getContent()).thenReturn((String) r);
                return resp;
            });
            return req;
        }
    }

    /** 测试用选项：中文、可加工具、可换模型 */
    static class Opts extends ReActOptions {
        final List<FunctionTool> tools = new ArrayList<>();
        ChatModel model;

        Opts() {
            super(mock(ChatModel.class));
        }

        @Override
        public Locale getLocale() {
            return Locale.CHINESE;
        }

        @Override
        public Collection<FunctionTool> getTools() {
            return tools;
        }

        @Override
        public ChatModel getChatModel() {
            return model != null ? model : super.getChatModel();
        }
    }

    static ReActTrace trace(boolean nativeTool) {
        ReActTrace trace = mock(ReActTrace.class);
        Opts options = new Opts();
        when(trace.getOptions()).thenReturn(options);
        ReActAgentConfig cfg = mock(ReActAgentConfig.class);
        when(cfg.getStyle()).thenReturn(nativeTool ? ReActStyle.NATIVE_TOOL : ReActStyle.STRUCTURED_TEXT);
        when(trace.getConfig()).thenReturn(cfg);
        when(trace.getAgentName()).thenReturn("T");
        Map<String, Object> extras = new HashMap<>();
        when(trace.getExtras()).thenReturn(extras);
        doAnswer(inv -> extras.put(inv.getArgument(0), inv.getArgument(1))).when(trace).setExtra(anyString(), any());
        when(trace.getExtraAs(anyString())).thenAnswer(inv -> extras.get(inv.<String>getArgument(0)));
        return trace;
    }

    /** 初心 + 若干工具组（每个结果 payloadWords 个词） */
    static List<ChatMessage> history(int groups, int payloadWords) {
        List<ChatMessage> list = new ArrayList<>();
        list.add(ChatMessage.ofUser("task: write docs").addMetadata(AgentTrace.META_FIRST, 1));
        for (int i = 0; i < groups; i++) {
            List<ToolCall> calls = new ArrayList<>();
            calls.add(new ToolCall("0", "c" + i, "read", "{}", Utils.asMap()));
            list.add(new AssistantMessage("read " + i, "", calls, null));
            list.add(ChatMessage.ofTool("FILE-" + i + "-HEAD " + words(payloadWords) + " FILE-" + i + "-TAIL", "read", "c" + i));
        }
        return list;
    }

    static String words(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append("word").append(i).append(' ');
        }
        return sb.toString();
    }

    static CompressionContext context(List<ChatMessage> messages, int requestTokens, long window, boolean force) {
        return new CompressionContext("SYS", messages, requestTokens, window, force);
    }

    static String instruction(Locale l) {
        return AgentI18n.get(l, AgentI18nKeys.COMPRESS_HIERARCHICAL_CONVERSATION_LEAD) + "\n\n"
                + AgentI18n.fmt(l, AgentI18nKeys.COMPRESS_HIERARCHICAL_SYSTEM,
                "position", AgentI18n.get(l, AgentI18nKeys.COMPRESS_HIERARCHICAL_HEADING_POSITION),
                "next", AgentI18n.get(l, AgentI18nKeys.COMPRESS_HIERARCHICAL_HEADING_NEXT),
                "logic", AgentI18n.fmt(l, AgentI18nKeys.COMPRESS_HIERARCHICAL_LOGIC_CONVERSATION,
                        "prefix", HierarchicalCompressionStrategy.getSummaryPrefix(l)));
    }

    @Test
    public void reusesReasonRequestPrefixAndAppendsInstruction() {
        FakeModel fake = new FakeModel(COMPLETE);
        ReActTrace trace = trace(true);
        ((Opts) trace.getOptions()).tools.add(new FunctionToolDesc("read").description("read file").doHandle(a -> "x"));
        List<ChatMessage> messages = history(3, 10);

        ChatMessage result = new HierarchicalCompressionStrategy().conversationMode(true)
                .compress(fake.model, 1, trace, messages.subList(1, 5), context(messages, 2000, 32000, false));

        assertNotNull(result);
        assertTrue(result.getContent().endsWith(COMPLETE));
        assertEquals(1, fake.conversations.size());
        assertTrue(fake.transcripts.isEmpty(), "no transcript fallback");

        List<ChatMessage> sent = fake.conversations.get(0);
        // 系统提示 + 原样消息（同一对象，前缀一致）+ 摘要指令
        assertTrue(sent.get(0) instanceof SystemMessage);
        assertEquals("SYS", sent.get(0).getContent());
        for (int i = 0; i < messages.size(); i++) {
            assertSame(messages.get(i), sent.get(i + 1));
        }
        assertEquals(messages.size() + 2, sent.size());
        assertEquals(instruction(Locale.CHINESE), sent.get(sent.size() - 1).getContent());

        // 工具定义与推理请求一致，不自动执行工具
        ChatOptions o = fake.conversationOptions.get(0);
        assertEquals(1, o.tools().size());
        assertFalse(o.isAutoToolCall());
        // 滚动摘要已提交
        assertEquals(COMPLETE, trace.getExtraAs("agent:summary:hierarchical"));
    }

    @Test
    public void nudgesOnceWhenTemplateMissing() {
        FakeModel fake = new FakeModel("just some text", COMPLETE);
        List<ChatMessage> messages = history(3, 10);

        ChatMessage result = new HierarchicalCompressionStrategy().conversationMode(true)
                .compress(fake.model, 1, trace(true), messages.subList(1, 5), context(messages, 2000, 32000, false));

        assertEquals(2, fake.conversations.size());
        List<ChatMessage> second = fake.conversations.get(1);
        // 前缀不变，末尾追加提醒
        assertEquals(fake.conversations.get(0).size() + 1, second.size());
        assertEquals(AgentI18n.fmt(Locale.CHINESE, AgentI18nKeys.COMPRESS_HIERARCHICAL_NUDGE,
                        "position", "当前断点", "next", "下一步"),
                second.get(second.size() - 1).getContent());
        assertTrue(result.getContent().endsWith(COMPLETE));
        assertFalse(result.hasMetadata(CompressionUtil.META_SUMMARY_INCOMPLETE));
    }

    @Test
    public void incompleteAfterNudgeIsKeptAndMarked() {
        FakeModel fake = new FakeModel("first text", "second text");
        List<ChatMessage> messages = history(3, 10);

        ChatMessage result = new HierarchicalCompressionStrategy().conversationMode(true)
                .compress(fake.model, 1, trace(true), messages.subList(1, 5), context(messages, 2000, 32000, false));

        assertTrue(result.getContent().endsWith("second text"));
        assertTrue(result.hasMetadata(CompressionUtil.META_SUMMARY_INCOMPLETE));
        assertTrue(fake.transcripts.isEmpty());
    }

    @Test
    public void noTextTwiceFallsBackToTranscript() {
        // 两次都没写出文本（如去调工具）→ 回退文本稿方式
        FakeModel fake = new FakeModel("", "", COMPLETE);
        List<ChatMessage> messages = history(3, 10);

        ChatMessage result = new HierarchicalCompressionStrategy().conversationMode(true)
                .compress(fake.model, 1, trace(true), messages.subList(1, 5), context(messages, 2000, 32000, false));

        assertEquals(2, fake.conversations.size());
        assertEquals(1, fake.transcripts.size());
        assertTrue(result.getContent().endsWith(COMPLETE));
    }

    @Test
    public void forcedCompressionClipsOlderToolOutputsAndKeepsNewestGroup() {
        FakeModel fake = new FakeModel(COMPLETE);
        List<ChatMessage> messages = history(4, 1500);

        new HierarchicalCompressionStrategy().conversationMode(true)
                .compress(fake.model, 1, trace(true), messages.subList(1, 7), context(messages, 9000, 32000, true));

        assertEquals(1, fake.conversations.size());
        List<ChatMessage> sent = fake.conversations.get(0);
        for (int i = 1; i < sent.size() - 1; i++) {
            ChatMessage m = sent.get(i);
            if (m instanceof ToolMessage) {
                assertTrue(m.getContent().contains("-HEAD") && m.getContent().contains("-TAIL"), "head/tail kept");
            }
        }
        ChatMessage newest = sent.get(sent.size() - 2);
        assertSame(messages.get(messages.size() - 1), newest, "newest group untouched");
        ChatMessage older = sent.get(2);
        assertTrue(older.getContent().length() < messages.get(2).getContent().length(), "older output clipped");
    }

    @Test
    public void promptTooLongRetriesClippedThenFallsBack() {
        FakeModel fake = new FakeModel(new IllegalStateException("prompt is too long"),
                new IllegalStateException("prompt is too long"), COMPLETE);
        List<ChatMessage> messages = history(4, 1500);

        ChatMessage result = new HierarchicalCompressionStrategy().conversationMode(true)
                .compress(fake.model, 1, trace(true), messages.subList(1, 7), context(messages, 9000, 32000, false));

        assertEquals(2, fake.conversations.size(), "full then clipped");
        assertTrue(fake.conversations.get(1).get(2).getContent().length() < messages.get(2).getContent().length());
        assertEquals(1, fake.transcripts.size(), "then transcript");
        assertTrue(result.getContent().endsWith(COMPLETE));
    }

    @Test
    public void doesNotFitAndNothingToClipFallsBack() {
        FakeModel fake = new FakeModel(COMPLETE);
        List<ChatMessage> messages = history(3, 10);

        new HierarchicalCompressionStrategy().conversationMode(true)
                .compress(fake.model, 1, trace(true), messages.subList(1, 5), context(messages, 31000, 32000, false));

        assertTrue(fake.conversations.isEmpty());
        assertEquals(1, fake.transcripts.size());
    }

    @Test
    public void disabledByDefaultUsesTranscript() {
        FakeModel fake = new FakeModel(COMPLETE);
        List<ChatMessage> messages = history(3, 10);

        new HierarchicalCompressionStrategy()
                .compress(fake.model, 1, trace(true), messages.subList(1, 5), context(messages, 2000, 32000, false));

        assertTrue(fake.conversations.isEmpty());
        assertEquals(1, fake.transcripts.size());
    }

    @Test
    public void nonToolStyleSendsNoTools() {
        FakeModel fake = new FakeModel(COMPLETE);
        ReActTrace trace = trace(false);
        ((Opts) trace.getOptions()).tools.add(new FunctionToolDesc("read").description("read file").doHandle(a -> "x"));
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.ofUser("task").addMetadata(AgentTrace.META_FIRST, 1));
        messages.add(ChatMessage.ofAssistant("Thought: t\nAction: read"));
        messages.add(ChatMessage.ofUser("Observation: r"));

        new HierarchicalCompressionStrategy().conversationMode(true)
                .compress(fake.model, 1, trace, messages.subList(1, 3), context(messages, 2000, 32000, false));

        assertEquals(1, fake.conversations.size());
        assertTrue(fake.conversationOptions.get(0).tools().isEmpty());
    }

    @Test
    public void interceptorPassesFullContextAndCompositeForwards() {
        FakeModel fake = new FakeModel(COMPLETE);
        ReActTrace trace = trace(true);
        Prompt memory = Prompt.of();
        // 工具结果较大：只按 Token 触发，窗口调到刚好超过阈值；整段对话请求加摘要指令仍放得进模型窗口（阈值只占窗口 75%）
        List<ChatMessage> messages = history(12, 400);
        for (ChatMessage m : messages) {
            memory.addMessage(m);
        }
        when(trace.getWorkingMemory()).thenReturn(memory);
        ((Opts) trace.getOptions()).model = fake.model;

        ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(10,
                new CompositeCompressionStrategy(new HierarchicalCompressionStrategy().conversationMode(true)));
        CompressionWindows.triggerJustAbove(interceptor, memory.getMessages(), "SYSTEM-PROMPT");
        interceptor.onReasonStart(trace, new StringBuilder("SYSTEM-PROMPT"));

        assertEquals(1, fake.conversations.size());
        List<ChatMessage> sent = fake.conversations.get(0);
        assertEquals("SYSTEM-PROMPT", sent.get(0).getContent());
        // 完整工作记忆（含将被保留的尾部）都在请求里
        assertSame(messages.get(messages.size() - 1), sent.get(sent.size() - 2));
        assertTrue(memory.getMessages().stream().anyMatch(m -> m.getContent() != null && m.getContent().endsWith(COMPLETE)));
    }
}
