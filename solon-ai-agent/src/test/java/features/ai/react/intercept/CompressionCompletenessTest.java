package features.ai.react.intercept;

import org.junit.jupiter.api.Test;
import org.noear.solon.Utils;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.react.ReActAgentConfig;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.ReActStyle;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.intercept.CompressionContext;
import org.noear.solon.ai.agent.react.intercept.CompressionStrategy;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.tool.ToolCall;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 压缩完整性不变式（gitee IKZUUD）：策略成功时，每条非初心历史要么交给了策略，要么仍在工作记忆里；
 * 保留下来的普通消息是原序列连续的尾部（中间无断档），工具调用与结果不被拆开，条数不超预算。
 */
public class CompressionCompletenessTest {

    /** 记录每次交给策略的消息，返回一条小摘要 */
    static class RecordingStrategy implements CompressionStrategy {
        final Set<ChatMessage> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        int calls;

        @Override
        public ChatMessage compress(ChatModel chatModel, int maxRetries, ReActTrace trace, List<ChatMessage> messages,
                                    CompressionContext context) {
            calls++;
            seen.addAll(messages);
            return ChatMessage.ofUser("summary-" + calls);
        }
    }

    private ReActTrace newTrace(Prompt memory, boolean nativeTool) {
        ReActTrace trace = mock(ReActTrace.class);
        when(trace.getWorkingMemory()).thenReturn(memory);
        when(trace.getAgentName()).thenReturn("T");
        ReActAgentConfig cfg = mock(ReActAgentConfig.class);
        when(cfg.getStyle()).thenReturn(nativeTool ? ReActStyle.NATIVE_TOOL : ReActStyle.STRUCTURED_TEXT);
        when(trace.getConfig()).thenReturn(cfg);
        when(trace.getOptions()).thenReturn(new ReActOptions(mock(ChatModel.class)));
        return trace;
    }

    /** 随机生成历史：普通文本、单结果工具组、多结果工具组混合 */
    private List<ChatMessage> history(Random rnd, int size, boolean nativeTool, int payloadChars) {
        List<ChatMessage> list = new ArrayList<>();
        int n = 0;
        while (list.size() < size) {
            int kind = rnd.nextInt(4);
            String pad = payloadChars > 0 ? " " + words(payloadChars / 6) : "";
            if (kind == 0) {
                list.add(ChatMessage.ofAssistant("thought-" + n + pad));
            } else {
                int results = kind == 3 ? 2 : 1;
                if (nativeTool) {
                    List<ToolCall> calls = new ArrayList<>();
                    for (int r = 0; r < results; r++) {
                        calls.add(new ToolCall(String.valueOf(r), "c" + n + "_" + r, "read", "{}", Utils.asMap()));
                    }
                    list.add(new AssistantMessage("call-" + n, "", calls, null));
                    for (int r = 0; r < results; r++) {
                        list.add(ChatMessage.ofTool("result-" + n + "_" + r + pad, "read", "c" + n + "_" + r));
                    }
                } else {
                    list.add(ChatMessage.ofAssistant("Thought: t" + n + "\nAction: read"));
                    list.add(ChatMessage.ofUser("Observation: result-" + n + pad));
                }
            }
            n++;
        }
        return list;
    }

    private void check(String label, int maxMessages, int size, boolean nativeTool, boolean force, int forceLevel,
                       long contextLength, int payloadChars, long seed, int rounds) {
        Random rnd = new Random(seed);
        Prompt memory = Prompt.of();
        ChatMessage goal = ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1);
        memory.addMessage(goal);

        RecordingStrategy strategy = new RecordingStrategy();
        ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(maxMessages, strategy);
        if (contextLength > 0) {
            interceptor.setDefaultContextLength(contextLength);
        }
        ReActTrace trace = newTrace(memory, nativeTool);

        List<ChatMessage> all = new ArrayList<>();
        for (int round = 0; round < rounds; round++) {
            List<ChatMessage> added = history(rnd, size, nativeTool, payloadChars);
            all.addAll(added);
            for (ChatMessage m : added) {
                memory.addMessage(m);
            }

            int callsBefore = strategy.calls;
            if (force) {
                interceptor.onReasonRetry(trace, new RuntimeException("context_length_exceeded"), forceLevel, null);
            } else {
                interceptor.onReasonStart(trace, null);
            }

            String ctx = label + " round=" + round;
            // 一次压缩只调用一次策略（过期区与保护段合并总结，独占摘要预算）
            assertTrue(strategy.calls - callsBefore <= 1, ctx + ": strategy called " + (strategy.calls - callsBefore) + " times");
            List<ChatMessage> result = memory.getMessages();
            Set<ChatMessage> kept = Collections.newSetFromMap(new IdentityHashMap<>());
            kept.addAll(result);

            // 1. 完整性：每条原始消息要么在上下文里，要么交给过策略
            for (ChatMessage m : all) {
                assertTrue(kept.contains(m) || strategy.seen.contains(m),
                        ctx + ": message lost without being summarized: " + m.getContent());
            }

            // 2. 初心保留
            assertSame(goal, result.get(0), ctx);

            // 3. 保留下来的普通消息是原序列连续的尾部
            List<ChatMessage> ordinary = new ArrayList<>();
            for (ChatMessage m : result) {
                if (!m.hasMetadata(AgentTrace.META_FIRST) && !m.hasMetadata(ContextCompressionInterceptor.META_COMPRESSED)) {
                    ordinary.add(m);
                }
            }
            if (!ordinary.isEmpty()) {
                int start = indexOfIdentity(all, ordinary.get(0));
                assertTrue(start >= 0, ctx);
                assertEquals(all.size() - start, ordinary.size(), ctx + ": kept window has a gap");
                for (int i = 0; i < ordinary.size(); i++) {
                    assertSame(all.get(start + i), ordinary.get(i), ctx + ": kept window out of order");
                }
            }

            // 4. 工具结果不孤立：保留区首条普通消息不能是工具结果
            if (!ordinary.isEmpty()) {
                ChatMessage head = ordinary.get(0);
                if (nativeTool) {
                    assertFalse(head instanceof org.noear.solon.ai.chat.message.ToolMessage, ctx + ": orphan tool result");
                } else {
                    assertFalse(head.getContent().startsWith("Observation:"), ctx + ": orphan observation");
                }
            }

            // 5. 压缩后的可变消息不超过条数预算（仅非强制、且确实发生压缩时检查）
            if (!force && strategy.calls > 0) {
                int variable = result.size() - 1;
                assertTrue(variable <= Math.max(10, maxMessages),
                        ctx + ": variable messages " + variable + " > " + Math.max(10, maxMessages));
            }
        }
    }

    private static int indexOfIdentity(List<ChatMessage> list, ChatMessage m) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == m) {
                return i;
            }
        }
        return -1;
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder(s.length() * n);
        for (int i = 0; i < n; i++) {
            sb.append(s);
        }
        return sb.toString();
    }

    @Test
    public void countLimitedRollingNeverLosesMessages() {
        for (int maxMessages : new int[]{10, 15, 40, 100}) {
            for (boolean nativeTool : new boolean[]{true, false}) {
                for (long seed = 1; seed <= 15; seed++) {
                    check("count max=" + maxMessages + " native=" + nativeTool + " seed=" + seed,
                            maxMessages, maxMessages + 11, nativeTool, false, 0, 0, 0, seed, 4);
                }
            }
        }
    }

    @Test
    public void plainTextHistoryReproducingIssue() {
        // 原始复现：1 条初心 + 20 条纯文本，maxMessages=10
        Prompt memory = Prompt.of();
        memory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        List<ChatMessage> steps = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            ChatMessage m = ChatMessage.ofAssistant("step-" + i);
            steps.add(m);
            memory.addMessage(m);
        }
        RecordingStrategy strategy = new RecordingStrategy();
        new ContextCompressionInterceptor(10, strategy).onReasonStart(newTrace(memory, false), null);

        for (ChatMessage m : steps) {
            assertTrue(memory.getMessages().contains(m) || strategy.seen.contains(m), m.getContent());
        }
        // 初心 + 摘要 + 9 条最近消息
        assertEquals(11, memory.getMessages().size());
        assertEquals("step-11", memory.getMessages().get(2).getContent());
    }

    @Test
    public void tokenLimitedRollingNeverLosesMessages() {
        for (boolean nativeTool : new boolean[]{true, false}) {
            for (long seed = 1; seed <= 10; seed++) {
                check("tokens native=" + nativeTool + " seed=" + seed,
                        100, 30, nativeTool, false, 0, 8_000, 400, seed, 4);
            }
        }
    }

    @Test
    public void largePayloadRollingCallsStrategyOncePerCompression() {
        // 大消息 + 小窗口：minReserved 保护起效、保护段需要总结的场景（原来会对过期区与保护段各调一次策略）
        for (boolean nativeTool : new boolean[]{true, false}) {
            for (long seed = 1; seed <= 10; seed++) {
                check("large native=" + nativeTool + " seed=" + seed,
                        100, 12, nativeTool, false, 0, 8_000, 3000, seed, 4);
            }
        }
    }

    /** 最新一组（并行读多个大文件）超过预算：截短其中的工具结果，不整组删除（参照 opencode：最新一轮只缩短不省略） */
    @Test
    public void newestOversizedGroupIsShrunkNotDropped() {
        for (boolean nativeTool : new boolean[]{true, false}) {
            Prompt memory = Prompt.of();
            memory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
            for (int i = 0; i < 6; i++) {
                memory.addMessage(ChatMessage.ofAssistant("thought-" + i));
            }
            ChatMessage action;
            List<String> heads = new ArrayList<>();
            List<ChatMessage> outputs = new ArrayList<>();
            if (nativeTool) {
                List<ToolCall> calls = new ArrayList<>();
                for (int r = 0; r < 4; r++) {
                    calls.add(new ToolCall(String.valueOf(r), "c" + r, "read", "{}", Utils.asMap()));
                }
                action = new AssistantMessage("read 4 files", "", calls, null);
                for (int r = 0; r < 4; r++) {
                    heads.add("FILE-" + r + "-HEAD");
                    outputs.add(ChatMessage.ofTool(heads.get(r) + " " + words(2500) + " FILE-" + r + "-TAIL", "read", "c" + r));
                }
            } else {
                action = ChatMessage.ofAssistant("Thought: read files\nAction: read");
                for (int r = 0; r < 3; r++) {
                    heads.add("FILE-" + r + "-HEAD");
                    outputs.add(ChatMessage.ofUser("Observation: " + heads.get(r) + " " + words(2500) + " FILE-" + r + "-TAIL"));
                }
            }
            memory.addMessage(action);
            for (ChatMessage m : outputs) {
                memory.addMessage(m);
            }

            RecordingStrategy strategy = new RecordingStrategy();
            ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(100, strategy);
            interceptor.setDefaultContextLength(16_000);
            interceptor.onReasonStart(newTrace(memory, nativeTool), null);

            List<ChatMessage> result = memory.getMessages();
            String ctx = "native=" + nativeTool + " " + result.size();
            assertTrue(result.stream().anyMatch(m -> m == action), ctx + ": newest action dropped");
            for (int r = 0; r < outputs.size(); r++) {
                String head = heads.get(r);
                ChatMessage kept = result.stream().filter(m -> m.getContent() != null && m.getContent().contains(head))
                        .findFirst().orElse(null);
                assertNotNull(kept, ctx + ": newest tool result " + r + " dropped");
                assertTrue(kept.getContent().contains("FILE-" + r + "-TAIL"), ctx + ": head/tail kept");
                assertTrue(kept.getContent().length() < outputs.get(r).getContent().length(), ctx + ": shrunk");
            }
            // 早于最新一组的消息交给了策略
            assertEquals(1, strategy.calls, ctx);
        }
    }

    private static String words(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append("word").append(i).append(' ');
        }
        return sb.toString();
    }

    @Test
    public void forcedCompressionNeverLosesMessages() {
        for (int level = 1; level <= 4; level++) {
            for (boolean nativeTool : new boolean[]{true, false}) {
                for (long seed = 1; seed <= 8; seed++) {
                    check("force level=" + level + " native=" + nativeTool + " seed=" + seed,
                            15, 20, nativeTool, true, level, 0, 0, seed, 3);
                }
            }
        }
    }

    @Test
    public void withoutStrategyWindowStillContiguousAndWithinBudget() {
        Prompt memory = Prompt.of();
        memory.addMessage(ChatMessage.ofUser("goal").addMetadata(AgentTrace.META_FIRST, 1));
        for (ChatMessage m : history(new Random(7), 30, true, 0)) {
            memory.addMessage(m);
        }
        new ContextCompressionInterceptor(10, null).onReasonStart(newTrace(memory, true), null);
        assertTrue(memory.getMessages().size() - 1 <= 10);
        assertFalse(memory.getMessages().get(1) instanceof org.noear.solon.ai.chat.message.ToolMessage);
    }
}
