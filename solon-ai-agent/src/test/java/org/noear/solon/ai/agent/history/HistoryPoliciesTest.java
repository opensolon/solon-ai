package org.noear.solon.ai.agent.history;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 历史策略：模式 / 分层与对齐 / 预算降档（纯离线）
 */
public class HistoryPoliciesTest {
    @Test
    public void toStringShowsModeAndParams() {
        assertEquals("simple", HistoryPolicies.simple().toString());
        assertEquals("tiered(fullRuns=3,digestRuns=10,maxRuns=50,maxTokensPercent=30,oldToolResultMaxChars=2000,alignStep=4)",
                HistoryPolicies.tiered().toString());
        assertTrue(HistoryPolicies.full().toString().startsWith("full(fullRuns=max,digestRuns=0,"));
    }

    @Test
    public void requiredLevel() {
        assertEquals(HistoryLevel.FINAL, HistoryPolicies.simple().requiredLevel());
        assertEquals(HistoryLevel.DIGEST, HistoryPolicies.digest().requiredLevel());
        assertEquals(HistoryLevel.FULL, HistoryPolicies.full().requiredLevel());
        assertEquals(HistoryLevel.FULL, HistoryPolicies.tiered().requiredLevel());
    }

    @Test
    public void recorderLevelFollowsPolicyAndDowngradesWithoutJournal() {
        InMemoryAgentSession session = InMemoryAgentSession.of("r");
        assertEquals(HistoryLevel.FULL, HistoryRecorder.begin(HistoryPolicies.full(), session).getLevel());
        assertEquals(HistoryLevel.DIGEST, HistoryRecorder.begin(HistoryPolicies.digest(), session).getLevel());
        assertEquals(HistoryLevel.FINAL, HistoryRecorder.begin(HistoryPolicies.simple(), session).getLevel());
        assertEquals(HistoryLevel.FINAL, HistoryRecorder.begin(null, session).getLevel());
        assertEquals(HistoryLevel.FINAL, new HistoryRecorder().getLevel());
        //会话不支持旁路日志：FULL 降为 DIGEST
        assertEquals(HistoryLevel.DIGEST, HistoryRecorder.begin(HistoryPolicies.full(), null).getLevel());
    }

    @Test
    public void modeIsDerivedFromParams() {
        //名字跟着内容走：改过参数的 full / digest 如实变成 tiered
        assertEquals(HistoryMode.TIERED, HistoryPolicies.full().fullRuns(3).getMode());
        assertTrue(HistoryPolicies.full().fullRuns(3).toString().startsWith("tiered(fullRuns=3,digestRuns=0,"));
        assertEquals(HistoryMode.TIERED, HistoryPolicies.digest().fullRuns(1).getMode());
        assertEquals(HistoryMode.FULL, HistoryPolicies.tiered().fullRuns(TieredHistoryPolicy.UNLIMITED).getMode());
        assertEquals(HistoryMode.DIGEST, HistoryPolicies.tiered().fullRuns(0).digestRuns(TieredHistoryPolicy.UNLIMITED).getMode());
        //同参数即相等，与从哪个工厂出发无关
        assertEquals(HistoryPolicies.digest(), HistoryPolicies.tiered().fullRuns(0).digestRuns(TieredHistoryPolicy.UNLIMITED));
    }

    @Test
    public void modeOfBuiltins() {
        assertEquals(HistoryMode.SIMPLE, HistoryPolicies.modeOf(HistoryPolicies.simple()));
        assertEquals(HistoryMode.SIMPLE, HistoryPolicies.modeOf(null));
        assertEquals(HistoryMode.TIERED, HistoryPolicies.modeOf(HistoryPolicies.tiered().fullRuns(1)));
        assertEquals(HistoryMode.FULL, HistoryPolicies.modeOf(HistoryPolicies.full()));
        assertNull(HistoryPolicies.modeOf(new HistoryPolicy() {
            @Override
            public HistoryLevel requiredLevel() {
                return HistoryLevel.FINAL;
            }

            @Override
            public java.util.List<ChatMessage> load(HistoryLoadContext ctx) {
                return new java.util.ArrayList<>();
            }
        }));
    }

    @Test
    public void modeCodesAndUnknownFallsBackToSimple() {
        assertEquals("simple", HistoryMode.SIMPLE.code());
        assertEquals("tiered", HistoryMode.TIERED.code());
        assertEquals(HistoryMode.SIMPLE, HistoryMode.of(" Simple "));
        assertEquals(HistoryMode.DIGEST, HistoryMode.of("DIGEST"));
        assertEquals(HistoryMode.TIERED, HistoryMode.of(" tiered "));
        //空或无法识别（含旧名 final）一律为缺省的 SIMPLE，不返回 null
        assertEquals(HistoryMode.SIMPLE, HistoryMode.of("final"));
        assertEquals(HistoryMode.SIMPLE, HistoryMode.of("finalOnly"));
        assertEquals(HistoryMode.SIMPLE, HistoryMode.of("unknown"));
        assertEquals(HistoryMode.SIMPLE, HistoryMode.of(""));
        assertEquals(HistoryMode.SIMPLE, HistoryMode.of(null));

        assertEquals(HistoryMode.SIMPLE, HistoryPolicies.modeOf(HistoryPolicies.of(HistoryMode.SIMPLE)));
        for (HistoryMode p : HistoryMode.values()) {
            assertEquals(p, HistoryPolicies.modeOf(HistoryPolicies.of(p)));
        }
        assertThrows(NullPointerException.class, () -> HistoryPolicies.of(null));
    }

    /** 造 n 轮只有结论的会话 */
    private static InMemoryAgentSession sessionOf(int n) {
        InMemoryAgentSession session = InMemoryAgentSession.of("t", 0);
        for (int i = 0; i < n; i++) {
            ChatMessage u = ChatMessage.ofUser("q" + i);
            u.addMetadata(AgentTrace.META_RUN_ID, "r" + i);
            AssistantMessage a = ChatMessage.ofAssistant("a" + i);
            a.addMetadata(AgentTrace.META_RUN_ID, "r" + i);
            a.addMetadata(HistoryRecorder.META_DIGEST, "- tool" + i + "() -> ok");
            session.addMessage(u);
            session.addMessage(a);
        }
        return session;
    }

    private static List<String> load(TieredHistoryPolicy policy, InMemoryAgentSession session) {
        List<String> out = new ArrayList<>();
        for (ChatMessage m : policy.load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, 96000, null))) {
            out.add(m.getContent());
        }
        return out;
    }

    @Test
    public void maxRunsBoundaryMovesInAlignedSteps() {
        TieredHistoryPolicy policy = HistoryPolicies.digest().digestRuns(0).maxRuns(4).alignStep(4);

        //n=5：起点 (5-4)/4*4=0 → 5 轮全保留
        assertEquals(10, load(policy, sessionOf(5)).size());
        //n=7：起点 0 → 7 轮
        assertEquals(14, load(policy, sessionOf(7)).size());
        //n=8：起点 4 → 4 轮（边界跳动一次）
        List<String> eight = load(policy, sessionOf(8));
        assertEquals(8, eight.size());
        assertEquals("q4", eight.get(0));

        //同一块内只追加：n=9 的前缀等于 n=8 的全部
        List<String> nine = load(policy, sessionOf(9));
        assertEquals(eight, nine.subList(0, eight.size()));
    }

    @Test
    public void tiersDigestThenFinal() {
        TieredHistoryPolicy policy = HistoryPolicies.digest().digestRuns(2).alignStep(1);
        List<String> out = load(policy, sessionOf(4));
        assertEquals("a0", out.get(1));
        assertEquals("a1", out.get(3));
        assertTrue(out.get(5).startsWith("a2") && out.get(5).contains("<tool-log"));
        assertTrue(out.get(7).startsWith("a3") && out.get(7).contains("<tool-log"));
    }

    @Test
    public void budgetDropsOldestFirst() {
        InMemoryAgentSession session = InMemoryAgentSession.of("b", 0);
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 2000; i++) {
            big.append("word ");
        }
        for (int i = 0; i < 6; i++) {
            ChatMessage u = ChatMessage.ofUser("q" + i);
            u.addMetadata(AgentTrace.META_RUN_ID, "r" + i);
            AssistantMessage a = ChatMessage.ofAssistant("a" + i + " " + big);
            a.addMetadata(AgentTrace.META_RUN_ID, "r" + i);
            session.addMessage(u);
            session.addMessage(a);
        }

        //压缩阈值 7500 × 50% ≈ 3750 token，每轮约 2000 token → 只剩最近 1 轮
        TieredHistoryPolicy policy = HistoryPolicies.digest().maxTokensPercent(50).alignStep(1);
        List<ChatMessage> out = policy.load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, 7500, null));
        assertEquals(2, out.size());
        assertEquals("q5", out.get(0).getContent());
    }

    @Test
    public void fullBudgetsByRecordedTokensAndLoadsOnlyKeptRuns() {
        List<String> loads = new ArrayList<>();
        InMemoryAgentSession session = new InMemoryAgentSession("lazy", 0) {
            final RunJournal inner = super.getRunJournal();
            final RunJournal counting = new RunJournal() {
                @Override
                public void append(String runId, List<ChatMessage> batch) {
                    inner.append(runId, batch);
                }

                @Override
                public List<ChatMessage> load(String runId) {
                    loads.add(runId);
                    return inner.load(runId);
                }

                @Override
                public void clear() {
                    inner.clear();
                }
            };

            @Override
            public RunJournal getRunJournal() {
                return counting;
            }
        };

        for (int i = 0; i < 4; i++) {
            String rid = "r" + i;
            ChatMessage u = ChatMessage.ofUser("q" + i);
            u.addMetadata(AgentTrace.META_RUN_ID, rid);
            AssistantMessage call = new AssistantMessage("", "", java.util.Collections.singletonList(
                    new org.noear.solon.ai.chat.tool.ToolCall("0", "c" + i, "tool_x", "{}", null)), null);
            session.getRunJournal().append(rid, HistoryRecorder.journalBatch(rid, "NATIVE_TOOL", call,
                    java.util.Collections.singletonList(ChatMessage.ofTool("ok", "tool_x", "c" + i))));
            AssistantMessage fin = ChatMessage.ofAssistant("a" + i);
            fin.addMetadata(AgentTrace.META_RUN_ID, rid);
            //前三轮记的日志很大（超预算），最后一轮很小
            fin.addMetadata(HistoryRecorder.META_JOURNAL, i < 3 ? 100000 : 10);
            session.addMessage(u);
            session.addMessage(fin);
        }

        //预算 75000 × 30% = 22500：从最旧开始逐级降档，r0、r1 先降到丢弃，r2 降为只留结论后就放得下，r3 完整回放；
        //余量足够，r0、r1 再按只留结论回填（不截断，跳过截断档：没完整回放的轮次一律不读日志）
        List<ChatMessage> out = HistoryPolicies.full().alignStep(1).oldToolResultMaxChars(0)
                .load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, 75000, null));
        assertEquals(java.util.Arrays.asList("USER", "ASSISTANT", "USER", "ASSISTANT", "USER", "ASSISTANT",
                "USER", "ASSISTANT", "TOOL", "ASSISTANT"), roles(out));
        assertEquals("a0", out.get(1).getContent());
        assertEquals("a1", out.get(3).getContent());
        assertEquals("a2", out.get(5).getContent());
        assertEquals(java.util.Collections.singletonList("r3"), loads, "只读最终完整回放的那一轮");
    }

    /** n 轮带旁路日志的会话，每轮一个工具结果（长度 resultChars），记录方式与运行时一致 */
    private static InMemoryAgentSession bigJournalSession(int n, int resultChars) {
        StringBuilder big = new StringBuilder();
        while (big.length() < resultChars) {
            big.append("word ");
        }

        InMemoryAgentSession session = InMemoryAgentSession.of("big", 0);
        for (int i = 0; i < n; i++) {
            String rid = "r" + i;
            ChatMessage u = ChatMessage.ofUser("q" + i);
            u.addMetadata(AgentTrace.META_RUN_ID, rid);
            AssistantMessage call = new AssistantMessage("", "", java.util.Collections.singletonList(
                    new org.noear.solon.ai.chat.tool.ToolCall("0", "c" + i, "tool_x", "{}", null)), null);
            List<ChatMessage> batch = HistoryRecorder.journalBatch(rid, "NATIVE_TOOL", call,
                    java.util.Collections.singletonList(ChatMessage.ofTool(big.toString(), "tool_x", "c" + i)));
            session.getRunJournal().append(rid, batch);
            AssistantMessage fin = ChatMessage.ofAssistant("a" + i);
            fin.addMetadata(AgentTrace.META_RUN_ID, rid);
            fin.addMetadata(HistoryRecorder.META_JOURNAL, HistoryRecorder.estimateTokens(batch));
            session.addMessage(u);
            session.addMessage(fin);
        }
        return session;
    }

    private static List<Integer> toolResultLengths(List<ChatMessage> out) {
        List<Integer> list = new ArrayList<>();
        for (ChatMessage m : out) {
            if (m instanceof org.noear.solon.ai.chat.message.ToolMessage) {
                list.add(m.getContent().length());
            }
        }
        return list;
    }

    @Test
    public void fullUnderBudgetTruncatesNothing() {
        //6 轮、每轮 5000 字的结果，预算充足：旧轮次也原样回放（不再有隐藏的「最近 3 轮不截断」）
        List<ChatMessage> out = HistoryPolicies.full().alignStep(1)
                .load(new HistoryLoadContext(bigJournalSession(6, 5000), 12, "NATIVE_TOOL", null, 1_000_000, null));
        List<Integer> lens = toolResultLengths(out);
        assertEquals(6, lens.size());
        for (int len : lens) {
            assertTrue(len >= 5000, "未超预算不截断: " + lens);
        }
    }

    @Test
    public void fullOverBudgetTrimsOldestBeforeDegrading() {
        InMemoryAgentSession session = bigJournalSession(4, 5000);
        TieredHistoryPolicy policy = HistoryPolicies.full().alignStep(1).maxTokensPercent(100).oldToolResultMaxChars(200);
        int fullCost = HistoryRecorder.estimateTokens(
                policy.load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, 1_000_000, null)));

        //每轮完整约 1000 token；预算比全部完整少 500：只截断最旧一轮就够，所有轮次都保留工具过程
        List<ChatMessage> out = policy.load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, fullCost - 500, null));
        List<Integer> lens = toolResultLengths(out);
        assertEquals(4, lens.size(), "截断档在工具记录档之前：轮次都还在");
        assertTrue(lens.get(0) < 500, "最旧的先截断: " + lens);
        for (int i = 1; i < 4; i++) {
            assertTrue(lens.get(i) >= 5000, "其余不动: " + lens);
        }
        assertTrue(out.get(2).getContent().contains("[truncated in history"));
    }

    /** 各轮的回放形态：0 丢弃、1 只有结论、2 截断、3 完整 */
    private static int[] replayStates(List<ChatMessage> out, int n) {
        int[] states = new int[n];
        for (ChatMessage m : out) {
            int i = Integer.parseInt(String.valueOf(m.getMetadata().get(AgentTrace.META_RUN_ID)).substring(1));
            if (m instanceof org.noear.solon.ai.chat.message.ToolMessage) {
                states[i] = m.getContent().contains("[truncated in history") ? 2 : 3;
            } else if (states[i] == 0) {
                states[i] = 1;
            }
        }
        return states;
    }

    @Test
    public void budgetDegradesWithinAlignedBlocks() {
        //步长 4：第 0 轮只有结论（最先降到丢弃），1~7 轮带完整日志。
        //无论预算多少，第一块（0~3）没降完之前，第二块（4~7）都不能动——否则块边界每次降档都会挪动，打断前缀缓存。
        //回填也按整块：第二块动了时，第一块要么整块丢弃、要么整块只留结论；且始终越旧保真越低
        InMemoryAgentSession session = bigJournalSession(8, 5000);
        List<ChatMessage> msgs = new ArrayList<>(session.getMessages());
        InMemoryAgentSession s2 = InMemoryAgentSession.of("align", 0);
        for (int i = 1; i < 8; i++) {
            s2.getRunJournal().append("r" + i, session.getRunJournal().load("r" + i));
        }
        for (ChatMessage m : msgs) {
            if ("r0".equals(m.getMetadata().get(AgentTrace.META_RUN_ID))) {
                ChatMessage copy = m instanceof AssistantMessage ? ChatMessage.ofAssistant(m.getContent()) : ChatMessage.ofUser(m.getContent());
                copy.addMetadata(AgentTrace.META_RUN_ID, "r0"); //没有日志估算：只能回放结论
                s2.addMessage(copy);
            } else {
                s2.addMessage(m);
            }
        }

        TieredHistoryPolicy policy = HistoryPolicies.full().alignStep(4).maxTokensPercent(100).oldToolResultMaxChars(200);
        int fullCost = HistoryRecorder.estimateTokens(
                policy.load(new HistoryLoadContext(s2, 12, "NATIVE_TOOL", null, 1_000_000, null)));

        for (int budget = fullCost; budget > 0; budget -= 10) {
            int[] st = replayStates(policy.load(new HistoryLoadContext(s2, 12, "NATIVE_TOOL", null, budget, null)), 8);
            boolean secondTouched = false;
            for (int i = 4; i < 8; i++) {
                secondTouched |= st[i] != 3;
            }
            String msg = "budget=" + budget + " states=" + java.util.Arrays.toString(st);
            if (secondTouched) {
                assertTrue(st[0] <= 1, msg);
                for (int i = 1; i < 4; i++) {
                    assertEquals(st[0], st[i], msg);
                }
            }
            for (int i = 1; i < 8; i++) {
                assertTrue(st[i - 1] <= st[i], msg);
            }
        }
    }

    private static String rid(int i) {
        return String.format("r%02d", i);
    }

    /**
     * n 轮（编号定宽，各轮同样大小），每轮带工具记录与一条小日志；日志估算记为 journalTokens
     * （预算按估算分配，实际日志很小，只测降档与回填）
     */
    private static InMemoryAgentSession runsSession(int n, int journalTokens) {
        InMemoryAgentSession session = InMemoryAgentSession.of("runs", 0);
        for (int i = 0; i < n; i++) {
            String rid = rid(i);
            ChatMessage u = ChatMessage.ofUser("q" + rid);
            u.addMetadata(AgentTrace.META_RUN_ID, rid);
            AssistantMessage call = new AssistantMessage("", "", java.util.Collections.singletonList(
                    new org.noear.solon.ai.chat.tool.ToolCall("0", "c" + i, "tool_x", "{}", null)), null);
            session.getRunJournal().append(rid, HistoryRecorder.journalBatch(rid, "NATIVE_TOOL", call,
                    java.util.Collections.singletonList(ChatMessage.ofTool("ok", "tool_x", "c" + i))));
            AssistantMessage fin = ChatMessage.ofAssistant("a" + rid);
            fin.addMetadata(AgentTrace.META_RUN_ID, rid);
            fin.addMetadata(HistoryRecorder.META_DIGEST, "- tool_x() -> ok");
            fin.addMetadata(HistoryRecorder.META_JOURNAL, journalTokens);
            session.addMessage(u);
            session.addMessage(fin);
        }
        return session;
    }

    /** 各轮回放形态：- 丢弃、F 只留结论、D 结论 + 工具记录、T 截断、U 完整 */
    private static String shapes(List<ChatMessage> out, int n) {
        char[] s = new char[n];
        java.util.Arrays.fill(s, '-');
        for (ChatMessage m : out) {
            int i = Integer.parseInt(String.valueOf(m.getMetadata().get(AgentTrace.META_RUN_ID)).substring(1));
            if (m instanceof org.noear.solon.ai.chat.message.ToolMessage) {
                s[i] = m.getContent().contains("[truncated in history") ? 'T' : 'U';
            } else if (m instanceof AssistantMessage && m.getContent().contains("<tool-log")) {
                s[i] = 'D';
            } else if (s[i] == '-') {
                s[i] = 'F';
            }
        }
        return new String(s);
    }

    /** 各轮按某档（由策略决定，预算充足）投影后的估算 token，与加载器逐轮计费同口径 */
    private static long[] costsOf(TieredHistoryPolicy policy, InMemoryAgentSession session, int n) {
        List<List<ChatMessage>> byRun = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            byRun.add(new ArrayList<>());
        }
        for (ChatMessage m : policy.load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, Long.MAX_VALUE / 200, null))) {
            byRun.get(Integer.parseInt(String.valueOf(m.getMetadata().get(AgentTrace.META_RUN_ID)).substring(1))).add(m);
        }
        long[] costs = new long[n];
        for (int i = 0; i < n; i++) {
            costs[i] = HistoryRecorder.estimateTokens(byRun.get(i));
        }
        return costs;
    }

    /** 按期望形态求和（F/D 按实测，U = 结论 + 日志估算） */
    private static long budgetOf(String shapes, long[] fin, long[] digest, int journalTokens) {
        long sum = 0;
        for (int i = 0; i < shapes.length(); i++) {
            char c = shapes.charAt(i);
            if (c == 'F') {
                sum += fin[i];
            } else if (c == 'D') {
                sum += digest[i];
            } else if (c == 'U') {
                sum += fin[i] + journalTokens;
            }
        }
        return sum;
    }

    @Test
    public void budgetRestoresConclusionsWithSlack() {
        //完整模式 10 轮、步长 4：块 0~3 先降到丢弃，接着块 4~7 降到工具记录就放得下了；
        //这时余量刚好容得下 0~3 的结论，应补回而不是白丢
        int n = 10;
        int journal = 8000;
        InMemoryAgentSession session = runsSession(n, journal);
        long[] fin = costsOf(HistoryPolicies.digest().digestRuns(0), session, n);
        long[] digest = costsOf(HistoryPolicies.digest(), session, n);
        TieredHistoryPolicy policy = HistoryPolicies.full().maxTokensPercent(100).oldToolResultMaxChars(0);

        long budget = budgetOf("FFFFDDDDUU", fin, digest, journal);
        assertEquals("FFFFDDDDUU", shapes(policy.load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, budget, null)), n));

        //差 1 个 token 就放不下整块结论：整块不补（不会只补半块）
        assertEquals("----DDDDUU", shapes(policy.load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, budget - 1, null)), n));
    }

    @Test
    public void budgetKeepsRecentFullInTiered() {
        //分层缺省参数、步长 4、50 轮：44~49 完整、36~43 工具记录、更早只留结论。
        //超预算时仍是越旧越先让出：最近 2 轮保持完整，余量只用来补回最近丢弃的结论（从新到旧、按块）
        int n = 50;
        int journal = 8000;
        InMemoryAgentSession session = runsSession(n, journal);
        long[] fin = costsOf(HistoryPolicies.digest().digestRuns(0), session, n);
        long[] digest = costsOf(HistoryPolicies.digest(), session, n);
        TieredHistoryPolicy policy = HistoryPolicies.tiered().maxTokensPercent(100).oldToolResultMaxChars(0);

        StringBuilder expect = new StringBuilder();
        for (int i = 0; i < n; i++) {
            expect.append(i < 28 ? '-' : i < 44 ? 'F' : i < 48 ? 'D' : 'U');
        }
        long budget = budgetOf(expect.toString(), fin, digest, journal);
        assertEquals(expect.toString(), shapes(policy.load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, budget, null)), n));
    }

    @Test
    public void backfillStopsAtMaxRuns() {
        //maxRuns=4、步长 1：只在最近 4 轮里降档与回填，余量再大也不补 maxRuns 之外的轮次
        int n = 8;
        int journal = 8000;
        InMemoryAgentSession session = runsSession(n, journal);
        long[] fin = costsOf(HistoryPolicies.digest().digestRuns(0), session, n);
        TieredHistoryPolicy policy = HistoryPolicies.full().maxRuns(4).alignStep(1).maxTokensPercent(100).oldToolResultMaxChars(0);

        long budget = fin[7] + journal + 1000;
        assertEquals("----FFDU", shapes(policy.load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, budget, null)), n));
    }

    @Test
    public void zeroRunsTierIsEmptyAfterAlignment() {
        //fullRuns=0 不能因为起点向下对齐而把最近 n%step 轮划进完整档：
        //会话以前按完整记过日志，切到摘要后也只回放工具记录；fullRuns=digestRuns=0 全部只留结论
        InMemoryAgentSession session = runsSession(10, 8000);
        HistoryLoadContext ctx = new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, 1_000_000, null);
        assertEquals("DDDDDDDDDD", shapes(HistoryPolicies.digest().load(ctx), 10));
        assertEquals("FFFFFFFFFF", shapes(HistoryPolicies.digest().digestRuns(0).load(ctx), 10));
        assertEquals("FFFFFFFFDD", shapes(HistoryPolicies.tiered().fullRuns(0).digestRuns(1).load(ctx), 10));
    }

    @Test
    public void simpleExcludesCurrentRunBeforeWindow() {
        //加载时本轮用户消息已写入会话：先排除本轮再取窗口，带满 N 条（与写入前加载一致）
        InMemoryAgentSession session = sessionOf(3);
        ChatMessage current = ChatMessage.ofUser("now");
        current.addMetadata(AgentTrace.META_RUN_ID, "r9");
        session.addMessage(current);

        List<String> out = new ArrayList<>();
        for (ChatMessage m : HistoryPolicies.simple().load(new HistoryLoadContext(session, 4, "NATIVE_TOOL", null, 96000, "r9"))) {
            out.add(m.getContent());
        }
        assertEquals(java.util.Arrays.asList("q1", "a1", "q2", "a2"), out);
    }

    private static ChatMessage ofRun(ChatMessage m, String runId) {
        m.addMetadata(AgentTrace.META_RUN_ID, runId);
        return m;
    }

    /** 角色:内容（历史里的助手消息只留文本，按这个口径比较） */
    private static List<String> shape(List<ChatMessage> list) {
        List<String> out = new ArrayList<>();
        for (ChatMessage m : list) {
            out.add(m.getRole().name() + ":" + m.getContent());
        }
        return out;
    }

    private static void addCurrentRun(InMemoryAgentSession session) {
        session.addMessage(ofRun(ChatMessage.ofUser("now"), "r9"));
        session.addMessage(ofRun(ChatMessage.ofUser("and this"), "r9"));
    }

    @Test
    public void simpleMatchesLatestMessagesSafeTruncation() {
        //与会话的安全截断同口径（窗口先按块对齐）：窗口落在答复、工具链上都退到用户消息；本轮写入会话前后加载结果一致
        InMemoryAgentSession session = InMemoryAgentSession.of("f", 0);
        session.addMessage(ofRun(ChatMessage.ofUser("q0"), "r0"));
        session.addMessage(ofRun(ChatMessage.ofAssistant("a0"), "r0"));
        session.addMessage(ofRun(ChatMessage.ofUser("q1"), "r1"));
        //其它智能体写入的工具链
        session.addMessage(new AssistantMessage("", "", java.util.Collections.singletonList(
                new org.noear.solon.ai.chat.tool.ToolCall("0", "c1", "tool_x", "{}", null)), null));
        session.addMessage(ChatMessage.ofTool("ok", "tool_x", "c1"));
        session.addMessage(ofRun(ChatMessage.ofAssistant("a1"), "r1"));
        session.addMessage(ofRun(ChatMessage.ofUser("q2"), "r2"));
        session.addMessage(ofRun(ChatMessage.ofAssistant("a2"), "r2"));

        List<List<String>> before = new ArrayList<>();
        for (int n = 1; n <= 9; n++) {
            List<String> expected = shape(session.getLatestMessages(SimpleHistoryPolicy.alignedWindow(8, n)));
            List<String> got = shape(HistoryPolicies.simple().load(new HistoryLoadContext(session, n, "NATIVE_TOOL", null, 96000, "r9")));
            assertEquals(expected, got, "window=" + n);
            before.add(got);
        }
        //窗口 1 / 3 / 5 落在答复或工具链上：都从用户消息开始
        assertEquals("USER:q2", before.get(0).get(0));
        assertEquals("USER:q1", before.get(2).get(0));
        assertEquals("USER:q1", before.get(4).get(0));

        addCurrentRun(session);
        for (int n = 1; n <= 9; n++) {
            List<String> got = shape(HistoryPolicies.simple().load(new HistoryLoadContext(session, n, "NATIVE_TOOL", null, 96000, "r9")));
            assertEquals(before.get(n - 1), got, "after write, window=" + n);
        }
    }

    @Test
    public void simpleAlignedWindowBounds() {
        //往轮不超过窗口：原样（全带）
        assertEquals(12, SimpleHistoryPolicy.alignedWindow(0, 12));
        assertEquals(12, SimpleHistoryPolicy.alignedWindow(12, 12));
        //窗口 12 块长 6：起点 1..5 都对齐到 0，6 跳到 6
        assertEquals(13, SimpleHistoryPolicy.alignedWindow(13, 12));
        assertEquals(17, SimpleHistoryPolicy.alignedWindow(17, 12));
        assertEquals(12, SimpleHistoryPolicy.alignedWindow(18, 12));
        //块长夹在 [2, 8]
        assertEquals(4 + 1, SimpleHistoryPolicy.alignedWindow(4 + 3, 4));
        assertEquals(100 + 7, SimpleHistoryPolicy.alignedWindow(100 + 15, 100));
        assertEquals(1 + 1, SimpleHistoryPolicy.alignedWindow(1 + 3, 1));
        //不溢出
        assertEquals(Integer.MAX_VALUE, SimpleHistoryPolicy.alignedWindow(5, Integer.MAX_VALUE));
    }

    @Test
    public void simpleWindowStartJumpsByBlockForPrefixCache() {
        //每轮一问一答：未对齐时起点每轮后移、历史前缀每轮都变；对齐后同一块内只追加，窗口 12（块长 6）每 3 轮才跳一次
        InMemoryAgentSession session = sessionOf(7);
        List<String> prev = shape(HistoryPolicies.simple().load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, 96000, "r99")));
        int jumps = 0;
        for (int r = 7; r < 19; r++) {
            session.addMessage(ofRun(ChatMessage.ofUser("q" + r), "r" + r));
            session.addMessage(ofRun(ChatMessage.ofAssistant("a" + r), "r" + r));

            List<String> cur = shape(HistoryPolicies.simple().load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, 96000, "r99")));
            assertTrue(cur.size() >= 12 && cur.size() <= 12 + 6 - 1, "size=" + cur.size() + " round=" + r);
            if (cur.size() < prev.size() || !cur.subList(0, prev.size()).equals(prev)) {
                jumps++;
            }

            //本轮写入会话后加载：与写入前一致
            session.addMessage(ofRun(ChatMessage.ofUser("now"), "r99"));
            assertEquals(cur, shape(HistoryPolicies.simple().load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, 96000, "r99"))),
                    "after write, round=" + r);
            session.removeLatestMessage(1);

            prev = cur;
        }
        //往轮 16..38 条，起点 4..26 对齐后只在 6/12/18/24 跳动
        assertEquals(4, jumps);
    }

    @Test
    public void simpleWithoutPriorUserMessage() {
        //往轮没有用户消息：会话会向后找到本轮的用户消息，不能因此截成空
        InMemoryAgentSession session = InMemoryAgentSession.of("nu", 0);
        session.addMessage(ChatMessage.ofAssistant("x"));
        session.addMessage(ChatMessage.ofAssistant("y"));
        session.addMessage(ChatMessage.ofAssistant("z"));

        List<String> before = shape(HistoryPolicies.simple().load(new HistoryLoadContext(session, 2, "NATIVE_TOOL", null, 96000, "r9")));
        assertEquals(shape(session.getLatestMessages(SimpleHistoryPolicy.alignedWindow(3, 2))), before);
        //窗口 2（块长 2）：起点 1 对齐到 0
        assertEquals(Arrays.asList("ASSISTANT:x", "ASSISTANT:y", "ASSISTANT:z"), before);

        addCurrentRun(session);
        assertEquals(before, shape(HistoryPolicies.simple().load(new HistoryLoadContext(session, 2, "NATIVE_TOOL", null, 96000, "r9"))));
    }

    @Test
    public void recorderSurvivesSnapshotRoundTrip(@org.junit.jupiter.api.io.TempDir java.io.File dir) {
        //HITL 挂起后重启：本轮档位与已记的工具记录要随 trace 快照读回
        org.noear.solon.ai.agent.session.FileAgentSession session =
                new org.noear.solon.ai.agent.session.FileAgentSession("rt", dir.getAbsolutePath());
        HistoryRecorder recorder = HistoryRecorder.begin(HistoryPolicies.tiered(), session);
        AssistantMessage call = new AssistantMessage("", "", java.util.Collections.singletonList(
                new org.noear.solon.ai.chat.tool.ToolCall("0", "c1", "tool_x", "{}", null)), null);
        recorder.onBatch(session, "r1", "NATIVE_TOOL", call,
                java.util.Collections.singletonList(ChatMessage.ofTool("ok", "tool_x", "c1")));
        session.getContext().put("__rec", recorder);
        session.updateSnapshot();

        org.noear.solon.ai.agent.session.FileAgentSession reopened =
                new org.noear.solon.ai.agent.session.FileAgentSession("rt", dir.getAbsolutePath());
        HistoryRecorder back = reopened.getContext().getAs("__rec");
        assertNotNull(back);
        assertEquals(HistoryLevel.FULL, back.getLevel());

        AssistantMessage fin = ChatMessage.ofAssistant("done");
        back.seal(fin, reopened);
        assertTrue(String.valueOf(fin.getMetadata().get(HistoryRecorder.META_DIGEST)).contains("tool_x"));
        assertTrue(((Number) fin.getMetadata().get(HistoryRecorder.META_JOURNAL)).longValue() > 0);
    }

    /** 一轮带旁路日志的会话（工具 tool_x） */
    private static InMemoryAgentSession journaledSession(String style) {
        InMemoryAgentSession session = InMemoryAgentSession.of("j", 0);
        ChatMessage u = ChatMessage.ofUser("q0");
        u.addMetadata(AgentTrace.META_RUN_ID, "r0");
        AssistantMessage call = new AssistantMessage("", "", java.util.Collections.singletonList(
                new org.noear.solon.ai.chat.tool.ToolCall("0", "c1", "tool_x", "{}", null)), null);
        ChatMessage result = ChatMessage.ofTool("ok", "tool_x", "c1");
        session.getRunJournal().append("r0", HistoryRecorder.journalBatch("r0", style, call,
                java.util.Collections.singletonList(result)));
        AssistantMessage fin = ChatMessage.ofAssistant("a0");
        fin.addMetadata(AgentTrace.META_RUN_ID, "r0");
        fin.addMetadata(HistoryRecorder.META_DIGEST, "- tool_x({}) -> ok");
        fin.addMetadata(HistoryRecorder.META_JOURNAL, 1);
        session.addMessage(u);
        session.addMessage(fin);
        return session;
    }

    private static List<String> roles(List<ChatMessage> list) {
        List<String> out = new ArrayList<>();
        for (ChatMessage m : list) {
            out.add(m.getRole().name());
        }
        return out;
    }

    @Test
    public void fullReplayDegradesWhenToolMissingOrStyleChanged() {
        InMemoryAgentSession session = journaledSession("NATIVE_TOOL");

        List<ChatMessage> ok = HistoryPolicies.full().load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", "tool_x"::equals, 96000, null));
        assertEquals(java.util.Arrays.asList("USER", "ASSISTANT", "TOOL", "ASSISTANT"), roles(ok));
        //回放的消息带原 runId，不带初心标记
        assertEquals("r0", ok.get(2).getMetadata().get(AgentTrace.META_RUN_ID));
        assertNull(ok.get(2).getMetadata().get(AgentTrace.META_FIRST));

        List<ChatMessage> noTool = HistoryPolicies.full().load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", n -> false, 96000, null));
        assertEquals(java.util.Arrays.asList("USER", "ASSISTANT"), roles(noTool));
        assertTrue(noTool.get(1).getContent().contains("<tool-log"));

        List<ChatMessage> otherStyle = HistoryPolicies.full().load(new HistoryLoadContext(session, 12, "TEXT", null, 96000, null));
        assertEquals(java.util.Arrays.asList("USER", "ASSISTANT"), roles(otherStyle));
    }

    @Test
    public void interruptedRunReplaysRecordedProcess() {
        //被中断的一轮：工具批次已记下，最终答复是宿主补写的取消消息（不走 seal）
        InMemoryAgentSession session = InMemoryAgentSession.of("i", 0);
        HistoryRecorder recorder = HistoryRecorder.begin(HistoryPolicies.tiered(), session);
        ChatMessage u = ChatMessage.ofUser("q0");
        u.addMetadata(AgentTrace.META_RUN_ID, "r0");
        session.addMessage(u);
        AssistantMessage call = new AssistantMessage("", "", java.util.Collections.singletonList(
                new org.noear.solon.ai.chat.tool.ToolCall("0", "c1", "task", "{}", null)), null);
        recorder.onBatch(session, "r0", "NATIVE_TOOL", call,
                java.util.Collections.singletonList(ChatMessage.ofTool("task_id=task-1", "task", "c1")));

        //对照：不打标记时只回放取消消息（修复前的行为）
        AssistantMessage bare = ChatMessage.ofAssistant("cancelled");
        bare.addMetadata(AgentTrace.META_RUN_ID, "r0");
        InMemoryAgentSession before = InMemoryAgentSession.of("i0", 0);
        before.getRunJournal().append("r0", session.getRunJournal().load("r0"));
        before.addMessage(u);
        before.addMessage(bare);
        assertEquals(java.util.Arrays.asList("USER", "ASSISTANT"),
                roles(HistoryPolicies.tiered().load(new HistoryLoadContext(before, 12, "NATIVE_TOOL", null, 96000, null))));

        //会话处于挂起也不影响：取消消息不是挂起占位
        session.pending(true, "waiting");
        AssistantMessage cancel = ChatMessage.ofAssistant("cancelled");
        cancel.addMetadata(AgentTrace.META_RUN_ID, "r0");
        recorder.sealInterrupted(cancel);
        session.pending(false, null);
        session.addMessage(cancel);

        assertNull(cancel.getMetadata().get(HistoryRecorder.META_KIND));
        assertEquals(Boolean.TRUE, cancel.getMetadata().get(AgentTrace.META_INTERRUPTED));
        List<ChatMessage> out = HistoryPolicies.tiered().load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, 96000, null));
        //取消文案不交给模型，过程之后是一条中断标记（用户消息）
        assertEquals(java.util.Arrays.asList("USER", "ASSISTANT", "TOOL", "USER"), roles(out));
        assertEquals("task_id=task-1", out.get(2).getContent());
        assertEquals(HistoryRecorder.INTERRUPTED_MARKER, out.get(3).getContent());
        assertEquals("r0", out.get(3).getMetadata().get(AgentTrace.META_RUN_ID));
        assertFalse(textOf(out).contains("cancelled"));

        //精简档位不记过程：只打中断标记
        AssistantMessage simple = ChatMessage.ofAssistant("cancelled");
        HistoryRecorder.begin(HistoryPolicies.simple(), session).sealInterrupted(simple);
        assertFalse(simple.getMetadata().containsKey(HistoryRecorder.META_DIGEST));
        assertFalse(simple.getMetadata().containsKey(HistoryRecorder.META_JOURNAL));
        assertEquals(Boolean.TRUE, simple.getMetadata().get(AgentTrace.META_INTERRUPTED));
    }

    private static String textOf(List<ChatMessage> list) {
        StringBuilder buf = new StringBuilder();
        for (ChatMessage m : list) {
            buf.append(m.getContent()).append('\n');
        }
        return buf.toString();
    }

    /** 一轮被中断的会话：取消消息先打标记，之后才写入第一批工具（取消消息先于停止执行线程） */
    private static InMemoryAgentSession sealedBeforeFirstBatch(HistoryPolicy policy, String cancelText, boolean partial) {
        InMemoryAgentSession session = InMemoryAgentSession.of("sb", 0);
        HistoryRecorder recorder = HistoryRecorder.begin(policy, session);
        ChatMessage u = ChatMessage.ofUser("q0");
        u.addMetadata(AgentTrace.META_RUN_ID, "r0");
        session.addMessage(u);

        AssistantMessage cancel = ChatMessage.ofAssistant(cancelText);
        cancel.addMetadata(AgentTrace.META_RUN_ID, "r0");
        if (partial) {
            cancel.addMetadata(AgentTrace.META_PARTIAL, true);
        }
        recorder.sealInterrupted(cancel);
        session.addMessage(cancel);

        AssistantMessage call = new AssistantMessage("", "", java.util.Collections.singletonList(
                new org.noear.solon.ai.chat.tool.ToolCall("0", "c1", "tool_x", "{}", null)), null);
        recorder.onBatch(session, "r0", "NATIVE_TOOL", call,
                java.util.Collections.singletonList(ChatMessage.ofTool("ok-late", "tool_x", "c1")));
        return session;
    }

    @Test
    public void interruptedRunReplaysBatchWrittenAfterSeal() {
        //第一批工具在取消消息打标记之后才写进旁路日志：提交标记至少为 1，仍能完整回放
        InMemoryAgentSession session = sealedBeforeFirstBatch(HistoryPolicies.tiered(), "cancelled", false);
        List<ChatMessage> out = HistoryPolicies.tiered().load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, 96000, null));
        assertEquals(java.util.Arrays.asList("USER", "ASSISTANT", "TOOL", "USER"), roles(out));
        assertEquals("ok-late", out.get(2).getContent());
        assertEquals(HistoryRecorder.INTERRUPTED_MARKER, out.get(3).getContent());

        //日志实际为空：降档，只剩提问与中断标记（仍不含取消文案）
        InMemoryAgentSession empty = InMemoryAgentSession.of("se", 0);
        empty.addMessage(session.getMessages().get(0));
        empty.addMessage(session.getMessages().get(1));
        List<ChatMessage> out2 = HistoryPolicies.tiered().load(new HistoryLoadContext(empty, 12, "NATIVE_TOOL", null, 96000, null));
        assertEquals(java.util.Arrays.asList("USER", "USER"), roles(out2));
        assertEquals(HistoryRecorder.INTERRUPTED_MARKER, out2.get(1).getContent());
    }

    @Test
    public void interruptedRunKeepsPartialTextAndMarksAllModes() {
        //半截文本：作为助手消息保留，再接中断标记
        InMemoryAgentSession session = sealedBeforeFirstBatch(HistoryPolicies.tiered(), "half an ans", true);
        List<ChatMessage> full = HistoryPolicies.tiered().load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, 96000, null));
        assertEquals(java.util.Arrays.asList("USER", "ASSISTANT", "TOOL", "ASSISTANT", "USER"), roles(full));
        assertEquals("half an ans", full.get(3).getContent());

        //摘要档：结论位是半截文本（无工具记录时）+ 中断标记
        InMemoryAgentSession digest = sealedBeforeFirstBatch(HistoryPolicies.digest(), "half an ans", true);
        List<ChatMessage> d = HistoryPolicies.digest().load(new HistoryLoadContext(digest, 12, "NATIVE_TOOL", null, 96000, null));
        assertEquals(java.util.Arrays.asList("USER", "ASSISTANT", "USER"), roles(d));
        assertTrue(d.get(1).getContent().startsWith("half an ans"));

        //精简：没有半截文本时取消文案换成中断标记（一换一），有时保留半截文本再接标记
        InMemoryAgentSession s1 = sealedBeforeFirstBatch(HistoryPolicies.simple(), "cancelled", false);
        List<ChatMessage> o1 = HistoryPolicies.simple().load(new HistoryLoadContext(s1, 12, "NATIVE_TOOL", null, 96000, null));
        assertEquals(java.util.Arrays.asList("USER", "USER"), roles(o1));
        assertEquals(HistoryRecorder.INTERRUPTED_MARKER, o1.get(1).getContent());

        InMemoryAgentSession s2 = sealedBeforeFirstBatch(HistoryPolicies.simple(), "half an ans", true);
        List<ChatMessage> o2 = HistoryPolicies.simple().load(new HistoryLoadContext(s2, 12, "NATIVE_TOOL", null, 96000, null));
        assertEquals(java.util.Arrays.asList("USER", "ASSISTANT", "USER"), roles(o2));
        assertEquals("half an ans", o2.get(1).getContent());

        //旧会话（没有中断标记）不变：原文回放
        InMemoryAgentSession legacy = InMemoryAgentSession.of("lg", 0);
        ChatMessage u = ChatMessage.ofUser("q0");
        legacy.addMessage(u);
        legacy.addMessage(ChatMessage.ofAssistant("用户已取消任务."));
        List<ChatMessage> o3 = HistoryPolicies.simple().load(new HistoryLoadContext(legacy, 12, "NATIVE_TOOL", null, 96000, null));
        assertEquals(java.util.Arrays.asList("USER", "ASSISTANT"), roles(o3));
    }

    @Test
    public void pendingPlaceholderIsSkippedInReplay() {
        InMemoryAgentSession session = journaledSession("NATIVE_TOOL");
        //同一轮先写过挂起占位（HITL），恢复后才有最终答复：占位不回放
        AssistantMessage pending = ChatMessage.ofAssistant("等待审批");
        pending.addMetadata(AgentTrace.META_RUN_ID, "r0");
        pending.addMetadata(HistoryRecorder.META_KIND, HistoryRecorder.KIND_PENDING);
        List<ChatMessage> msgs = new ArrayList<>(session.getMessages());
        msgs.add(1, pending);
        InMemoryAgentSession s2 = InMemoryAgentSession.of("p", 0);
        s2.getRunJournal().append("r0", session.getRunJournal().load("r0"));
        for (ChatMessage m : msgs) {
            s2.addMessage(m);
        }

        List<ChatMessage> out = HistoryPolicies.full().load(new HistoryLoadContext(s2, 12, "NATIVE_TOOL", null, 96000, null));
        assertEquals(java.util.Arrays.asList("USER", "ASSISTANT", "TOOL", "ASSISTANT"), roles(out));
        assertEquals("a0", out.get(3).getContent());
    }

    @Test
    public void legacyMessagesWithoutRunIdGroupByUserBoundary() {
        InMemoryAgentSession session = InMemoryAgentSession.of("l", 0);
        session.addMessage(ChatMessage.ofUser("q0"));
        session.addMessage(ChatMessage.ofAssistant("a0"));
        session.addMessage(ChatMessage.ofUser("q1"));
        session.addMessage(ChatMessage.ofAssistant("a1"));

        List<String> out = load(HistoryPolicies.full(), session);
        assertEquals(4, out.size());
        assertEquals("a1", out.get(3));
    }

    @Test
    public void foldInterruptedMarkersMergesIntoFollowingUser() {
        ChatMessage closing = ChatMessage.ofAssistant("");
        closing.addMetadata(AgentTrace.META_RUN_ID, "r1");
        ChatMessage marker = HistoryRecorder.interruptedMarker(closing);
        ChatMessage next = ChatMessage.ofUser("新问题");
        next.addMetadata(AgentTrace.META_RUN_ID, "r2");

        List<ChatMessage> in = Arrays.asList(ChatMessage.ofUser("旧问题"), marker, next);
        List<ChatMessage> out = HistoryRecorder.foldInterruptedMarkers(in);
        assertEquals(2, out.size());
        assertEquals(HistoryRecorder.INTERRUPTED_MARKER + "\n\n新问题", out.get(1).getContent());
        assertEquals("r2", out.get(1).getMetadata().get(AgentTrace.META_RUN_ID));
        //会话里的原消息不变
        assertEquals("新问题", next.getContent());

        //标记在最后（后面没有用户消息）：原样保留
        List<ChatMessage> tail = Arrays.asList(ChatMessage.ofUser("旧问题"), marker);
        assertSame(tail, HistoryRecorder.foldInterruptedMarkers(tail));

        //没有标记：原样返回同一个列表
        List<ChatMessage> plain = Arrays.asList(ChatMessage.ofUser("a"), ChatMessage.ofUser("b"));
        assertSame(plain, HistoryRecorder.foldInterruptedMarkers(plain));
    }
}
