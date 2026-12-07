package org.noear.solon.ai.harness.extension.goal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.inbox.RoundResult;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.InputOutcome;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class GoalInboxRoundTest {
    @TempDir Path workspace;
    private final AgentSession session = InMemoryAgentSession.of("goal-inbox");
    private final ExecutorService workers = Executors.newSingleThreadExecutor();
    private final BlockingQueue<HarnessInput> inputs = new LinkedBlockingQueue<>();
    private HarnessEngine engine;
    private GoalInboxFixture model;
    private GoalRuntime runtime;
    private Goal goal;

    @BeforeEach
    void setup() throws Exception {
        model = new GoalInboxFixture();
        engine = HarnessEngine.of(workspace.toString(), workspace.resolve("home").toString())
                .sessionProvider((id, parent, create) -> session.getSessionId().equals(id) ? session : null)
                .modelAdd(model.model()).build();
        // 与宿主一样只注册通用派发器，测试可精确控制 handle 时机。
        engine.addProgramDispatcher("host", session.getSessionId()::equals, inputs::add);
        runtime = new GoalRuntime(engine, BudgetThresholds.defaults(), 3, 3, false);
        goal = runtime.attach(session, "分析现状", 0, 0, 0);
    }

    @AfterEach
    void cleanup() {
        workers.shutdownNow();
        if (engine != null) engine.shutdown();
        if (model != null) model.close();
    }

    @Test
    void legacyExecutionApiIsRemoved() {
        assertThrows(ClassNotFoundException.class, () -> Class.forName(GoalRuntime.class.getPackage().getName() + ".GoalExecutor"));
        for (Class<?> type : new Class<?>[]{GoalExtension.class, GoalExtension.Builder.class, GoalRuntime.class}) {
            for (Method method : type.getDeclaredMethods()) {
                assertNotEquals("addExecutor", method.getName());
                assertFalse(method.getName().toLowerCase(Locale.ROOT).contains("defaultexecutor"));
            }
        }
    }

    /**
     * goal 提示词由 GoalPromptBuilder 拼装（精简/极简模式以目标原文开头），不解析 @子代理：
     * 否则只在预算吃紧时生效，并把提及从目标里剥掉。来源为模块常量。
     */
    @Test
    void programInputUsesSourceConstantAndDoesNotParseAgentMention() throws Exception {
        Future<Boolean> round = workers.submit(() -> runtime.runRound(session));
        HarnessInput offered = take();
        assertEquals(GoalExtension.SOURCE_GOAL, offered.getOrigin().getChannel());
        assertFalse(offered.isAgentAware());
        assertFalse(offered.isCommandAware());
        round.cancel(true);
        assertTrue(runtime.awaitRoundStopped(session, 3_000));
    }

    @Test
    void pauseBeforeRenderPreventsDispatch() throws Exception {
        runtime.pause(session, goal);
        assertEquals("dropped:stale", runtime.execute(session, goal, "old", null).getText());
        assertTrue(inputs.isEmpty());
    }

    @Test
    void pauseAfterRenderPreventsAdmission() throws Exception {
        Future<Boolean> round = workers.submit(() -> runtime.runRound(session));
        HarnessInput offered = take();
        runtime.pause(session, goal);
        assertNotEquals(InputOutcome.Kind.TASK, engine.handle(offered).getKind());
        assertFalse(round.get(3, TimeUnit.SECONDS));
        assertEquals(GoalStatus.PAUSED, goal.getStatus());
        assertNoIteration();
    }

    @Test
    void replacementAfterRenderDoesNotAdvanceEitherGoal() throws Exception {
        Future<Boolean> round = workers.submit(() -> runtime.runRound(session));
        HarnessInput offered = take();
        runtime.clear(session);
        Goal replacement = runtime.attach(session, "新目标", 0, 0, 0);
        assertNotEquals(InputOutcome.Kind.TASK, engine.handle(offered).getKind());
        round.get(3, TimeUnit.SECONDS);
        assertSame(replacement, runtime.state(session));
        assertEquals(0, replacement.getCurrentIteration());
        assertNoIteration();
    }

    @Test
    void userWinsOverOfferedGoalAndBusyGoalDoesNotQueue() throws Exception {
        Future<Boolean> round = workers.submit(() -> runtime.runRound(session));
        HarnessInput offered = take();
        InputOutcome user = engine.handle(HarnessInput.of(session, "user"));
        assertEquals(InputOutcome.Kind.TASK, user.getKind());
        try {
            assertEquals(InputOutcome.Kind.REJECTED, engine.handle(offered).getKind());
            round.get(3, TimeUnit.SECONDS);
            assertEquals("dropped:busy", runtime.execute(session, goal, "busy", null).getText());
            assertFalse(runtime.runRound(session));
            assertTrue(inputs.isEmpty());
            assertNoIteration();
        } finally {
            user.discard();
        }
    }

    @Test
    void waitingThreadCancellationPreventsLateAdmission() throws Exception {
        Future<Boolean> round = workers.submit(() -> runtime.runRound(session));
        HarnessInput offered = take();
        assertTrue(round.cancel(true));
        assertTrue(runtime.awaitRoundStopped(session, 3_000));
        assertNotEquals(InputOutcome.Kind.TASK, engine.handle(offered).getKind());
        assertNoIteration();
    }

    @Test
    void nonCompletingResultsDoNotAdvanceGoal() throws Exception {
        for (RoundResult.Reason reason : new RoundResult.Reason[]{RoundResult.Reason.SUSPENDED, RoundResult.Reason.CANCELLED}) {
            assertTrue(GoalOutcome.fromRound(new RoundResult(reason, null, true, "partial", 20,
                    Collections.singletonList("write"), null)).isSkipped());
        }
        assertEquals("not_started", GoalOutcome.fromRound(new RoundResult(RoundResult.Reason.FAILED, null,
                false, null, 0, Collections.emptyList(), new IllegalStateException("before reasoning"))).getText());
    }

    private HarnessInput take() throws InterruptedException {
        HarnessInput input = inputs.poll(3, TimeUnit.SECONDS);
        assertNotNull(input);
        assertTrue(input.isProgram());
        return input;
    }

    private void assertNoIteration() {
        assertEquals(0, goal.getCurrentIteration());
        assertEquals(0, goal.getConsecutiveErrors());
        assertNull(goal.getLastResult());
    }
}
