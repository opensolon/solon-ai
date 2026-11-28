package org.noear.solon.ai.agent.history;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 历史策略：模式 / 分层与对齐 / 预算降档（纯离线）
 */
public class HistoryPoliciesTest {
    @Test
    public void toStringShowsModeAndParams() {
        assertEquals("final", HistoryPolicies.finalOnly().toString());
        assertEquals("tiered(fullRuns=3,digestRuns=10,maxRuns=50,maxTokensPercent=30,oldToolResultMaxChars=2000,alignStep=4)",
                HistoryPolicies.tiered().toString());
        assertTrue(HistoryPolicies.full().toString().startsWith("full(fullRuns=max,digestRuns=0,"));
    }

    @Test
    public void requiredLevel() {
        assertEquals(HistoryLevel.FINAL, HistoryPolicies.finalOnly().requiredLevel());
        assertEquals(HistoryLevel.DIGEST, HistoryPolicies.digest().requiredLevel());
        assertEquals(HistoryLevel.FULL, HistoryPolicies.full().requiredLevel());
        assertEquals(HistoryLevel.FULL, HistoryPolicies.tiered().requiredLevel());
    }

    @Test
    public void recorderLevelFollowsPolicyAndDowngradesWithoutJournal() {
        InMemoryAgentSession session = InMemoryAgentSession.of("r");
        assertEquals(HistoryLevel.FULL, HistoryRecorder.begin(HistoryPolicies.full(), session).getLevel());
        assertEquals(HistoryLevel.DIGEST, HistoryRecorder.begin(HistoryPolicies.digest(), session).getLevel());
        assertEquals(HistoryLevel.FINAL, HistoryRecorder.begin(HistoryPolicies.finalOnly(), session).getLevel());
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
        assertEquals(HistoryMode.FINAL, HistoryPolicies.modeOf(HistoryPolicies.finalOnly()));
        assertEquals(HistoryMode.FINAL, HistoryPolicies.modeOf(null));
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
    public void modeCodesAndAliases() {
        assertEquals("final", HistoryMode.FINAL.code());
        assertEquals("tiered", HistoryMode.TIERED.code());
        assertEquals(HistoryMode.FINAL, HistoryMode.of(" FinalOnly "));
        assertEquals(HistoryMode.FINAL, HistoryMode.of("final_only"));
        assertEquals(HistoryMode.DIGEST, HistoryMode.of("DIGEST"));
        assertNull(HistoryMode.of("unknown"));
        assertNull(HistoryMode.of(null));

        assertTrue(HistoryPolicies.isFinalOnly(HistoryPolicies.of(HistoryMode.FINAL)));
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

        //预算 75000 × 30% = 22500：从最旧开始逐级降档，r0、r1 丢弃，r2 降为只留结论，r3 完整回放
        //（不截断，跳过截断档：没完整回放的轮次一律不读日志）
        List<ChatMessage> out = HistoryPolicies.full().alignStep(1).oldToolResultMaxChars(0)
                .load(new HistoryLoadContext(session, 12, "NATIVE_TOOL", null, 75000, null));
        assertEquals(java.util.Arrays.asList("USER", "ASSISTANT", "USER", "ASSISTANT", "TOOL", "ASSISTANT"), roles(out));
        assertEquals("q2", out.get(0).getContent());
        assertEquals("a2", out.get(1).getContent());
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
        //无论预算多少，第一块（0~3）没降完之前，第二块（4~7）都不能动——否则块边界每次降档都会挪动，打断前缀缓存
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
            if (secondTouched) {
                for (int i = 0; i < 4; i++) {
                    assertEquals(0, st[i], "budget=" + budget + " states=" + java.util.Arrays.toString(st));
                }
            }
        }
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
}
