package org.noear.solon.ai.harness;

import features.ai.harness.i18n.HarnessFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.InputOutcome;
import org.noear.solon.ai.harness.session.SessionSelections;

import java.nio.file.Path;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 新一轮没带代理时回退到会话级子代理选择（与模型、技能、MCP 同一口径）：
 * IM、后台任务唤醒、goal、loop 等不带代理的输入都交给用户在会话上选的子代理。
 */
class SessionAgentFallbackTest {
    @TempDir
    Path workspace;
    private HarnessEngine engine;
    private AgentSession session;

    @BeforeEach
    void setup() {
        engine = HarnessFixtures.engine(workspace);
        session = engine.getSession("session-agent-fallback");
    }

    @AfterEach
    void shutdown() {
        engine.shutdown();
    }

    @Test
    void inputWithoutAgentFallsBackToSessionSelection() {
        engine.setSessionAgent(session, "explore");
        assertEquals("explore", agentOf(HarnessInput.of(session, "看看目录")));
    }

    @Test
    void hostDecisionWinsOverSessionSelection() {
        engine.setSessionAgent(session, "explore");
        // 空串 = 本次明确用主代理
        assertNull(agentOf(HarnessInput.of(session, "hi").selectedAgent("")));
        assertNull(agentOf(HarnessInput.of(session, "hi").explicitAgent("")));
        assertEquals("plan", agentOf(HarnessInput.of(session, "hi").selectedAgent("plan")));
        // 正文开头的 @提及 优先于会话选择
        assertEquals("plan", agentOf(HarnessInput.of(session, "@plan 规划一下")));
    }

    @Test
    void invalidOrMainSelectionMeansMain() {
        SessionSelections.setAgent(session, "no-such-agent");
        assertNull(agentOf(HarnessInput.of(session, "hi")));
        // 桌面端把主代理记为 "main"
        SessionSelections.setAgent(session, "main");
        assertNull(agentOf(HarnessInput.of(session, "hi")));
    }

    @Test
    void goalAndLoopProgramRoundsFollowSessionSelection() {
        engine.setSessionAgent(session, "explore");
        // goal：不解析 @提及
        assertEquals("explore", agentOf(HarnessInput.ofProgram(session, "继续推进目标", "goal")));
        // loop：解析 @提及，没写提及时回退到会话选择
        assertEquals("explore", agentOf(HarnessInput.ofProgram(session, "定时检查", "loop").agentAware(true)));
        assertEquals("plan", agentOf(HarnessInput.ofProgram(session, "@plan 定时规划", "loop").agentAware(true)));
    }

    @Test
    void taskNoticeProgramRoundFollowsSessionSelection() throws Exception {
        BlockingQueue<HarnessInput> dispatched = new LinkedBlockingQueue<>();
        engine.addProgramDispatcher("test-host", null, dispatched::add);
        engine.setSessionAgent(session, "explore");

        TaskNoticeProgram.offer(engine, session, "k", () ->
                new TaskNoticeProgram.Notice("任务已完成", null, () -> true, () -> {
                }, trace -> {
                }));
        HarnessInput input = dispatched.poll(5, TimeUnit.SECONDS);
        assertNotNull(input, "应收到任务通知的程序输入");

        assertEquals("explore", agentOf(input));
    }

    /** 只装配不开流：返回本轮生效代理（主代理为 null） */
    private String agentOf(HarnessInput input) {
        InputOutcome outcome = engine.handle(input);
        try {
            assertEquals(InputOutcome.Kind.TASK, outcome.getKind());
            return outcome.getAgentName();
        } finally {
            outcome.discard();
        }
    }
}
