package org.noear.solon.ai.harness.agent;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 委派调用生命周期（{@link TaskRunState}）的状态表：启动、停止、正常结束三者谁先发生，结论只定一次。
 * 不依赖模型与引擎。
 */
class TaskRunStateTest {
    private static final String FAILURE = "failure";
    private static final String SUCCESS = "success";

    private static ExecutorService pool;

    @BeforeAll
    static void setUp() {
        pool = Executors.newFixedThreadPool(2);
    }

    @AfterAll
    static void tearDown() {
        pool.shutdownNow();
    }

    private static AgentSession session() {
        return InMemoryAgentSession.of("task-sub");
    }

    // ---------- 启动 ----------

    @Test
    void startEntersStartedAndRecordsSession() {
        TaskRunState s = new TaskRunState();
        AgentSession sub = session();
        assertTrue(s.start(() -> false, () -> sub));
        assertEquals(TaskRunState.Phase.STARTED, s.phase());
        assertSame(sub, s.startedSession());
    }

    @Test
    void stopRequestedBeforeStartPreventsStart() {
        TaskRunState s = new TaskRunState();
        assertNull(s.requestStop(), "还没启动：没有要停的子会话");

        AtomicBoolean invoked = new AtomicBoolean();
        assertFalse(s.start(() -> false, () -> {
            invoked.set(true);
            return session();
        }));
        assertFalse(invoked.get(), "已要求停止：启动动作不执行");
        assertEquals(TaskRunState.Phase.PENDING, s.phase());
        assertTrue(s.isStopRequested());
    }

    @Test
    void parentStoppedPreventsStart() {
        TaskRunState s = new TaskRunState();
        assertFalse(s.start(() -> true, TaskRunStateTest::session));
        assertNull(s.startedSession());
    }

    @Test
    void starterFailureStaysPending() {
        TaskRunState s = new TaskRunState();
        assertThrows(IllegalStateException.class, () -> s.start(() -> false, () -> {
            throw new IllegalStateException("boom");
        }));
        assertEquals(TaskRunState.Phase.PENDING, s.phase());
        assertNull(s.requestStop());
    }

    // ---------- 停止 ----------

    @Test
    void requestStopAfterStartReturnsSessionToCancel() {
        TaskRunState s = new TaskRunState();
        AgentSession sub = session();
        s.start(() -> false, () -> sub);
        assertSame(sub, s.requestStop());
    }

    @Test
    void requestStopAfterSettleDoesNotCancel() {
        TaskRunState s = new TaskRunState();
        s.start(() -> false, TaskRunStateTest::session);
        assertFalse(s.settle(() -> false));
        assertNull(s.requestStop(), "已正常结束：等真实结果，不去停它");
    }

    @Test
    void stopFreezesResultAndLaterEndIsIgnored() {
        TaskRunState s = new TaskRunState();
        s.start(() -> false, TaskRunStateTest::session);

        assertTrue(s.stop(FAILURE, "cancelled"));
        s.end(SUCCESS, null, false);

        TaskRunState.End end = s.end();
        assertEquals(FAILURE, end.status);
        assertEquals("cancelled", end.failureKind);
        assertTrue(s.settle(() -> false), "冻结后收到结束事件：按停止报");
    }

    @Test
    void stopBeforeStartAlsoFreezes() {
        TaskRunState s = new TaskRunState();
        assertTrue(s.stop(FAILURE, "cancelled"));
        assertEquals("cancelled", s.endFailureKind());
    }

    @Test
    void stopAfterSettleWaitsForRealResult() {
        TaskRunState s = new TaskRunState();
        s.start(() -> false, TaskRunStateTest::session);
        assertFalse(s.settle(() -> false));

        assertFalse(s.stop(FAILURE, "cancelled"), "已正常结束：不冻结");
        s.end(SUCCESS, null, false);
        assertEquals(SUCCESS, s.endStatus());
    }

    // ---------- 正常结束 ----------

    @Test
    void settleOnlyOnce() {
        TaskRunState s = new TaskRunState();
        s.start(() -> false, TaskRunStateTest::session);
        assertFalse(s.settle(() -> false));
        assertEquals(TaskRunState.Phase.SETTLED, s.phase());
        // 再次判定不改口径（哪怕此时父代理已停止）
        assertFalse(s.settle(() -> true));
    }

    @Test
    void settleReportsStoppedWhenStopRequestedOrParentStopped() {
        TaskRunState a = new TaskRunState();
        a.start(() -> false, TaskRunStateTest::session);
        a.requestStop();
        assertTrue(a.settle(() -> false));

        TaskRunState b = new TaskRunState();
        b.start(() -> false, TaskRunStateTest::session);
        assertTrue(b.settle(() -> true));
        assertEquals(TaskRunState.Phase.STARTED, b.phase());
    }

    // ---------- 结果 ----------

    @Test
    void stopKindPrefersFrozenKind() {
        TaskRunState s = new TaskRunState();
        assertEquals("interrupted", s.stopKindOr(() -> "interrupted"));
        s.stop(FAILURE, "cancelled");
        assertEquals("cancelled", s.stopKindOr(() -> "interrupted"));
    }

    @Test
    void endIfOpenOnlyFillsMissingResult() {
        TaskRunState s = new TaskRunState();
        s.end(SUCCESS, null, false);
        s.endIfOpen(FAILURE, "cancelled");
        assertEquals(SUCCESS, s.endStatus());

        TaskRunState t = new TaskRunState();
        t.endIfOpen(FAILURE, "cancelled");
        assertEquals(FAILURE, t.endStatus());
        t.end(SUCCESS, null, false);
        assertEquals(FAILURE, t.endStatus(), "补上的结果已冻结");
    }

    // ---------- 并发：不变量 ----------

    /** 启动与停止并发：要么启动后被停止看到（拿到子会话去停），要么停止后不启动，不会两边都落空 */
    @Test
    @Tag("stress")
    void startAndStopNeverBothMiss() throws Exception {
        for (int i = 0; i < 2000; i++) {
            final TaskRunState s = new TaskRunState();
            final AgentSession sub = session();
            final CountDownLatch go = new CountDownLatch(1);

            Future<Boolean> started = pool.submit(() -> {
                go.await();
                return s.start(() -> false, () -> sub);
            });
            Future<AgentSession> toCancel = pool.submit(() -> {
                go.await();
                return s.requestStop();
            });
            go.countDown();

            boolean didStart = started.get(5, TimeUnit.SECONDS);
            AgentSession cancelled = toCancel.get(5, TimeUnit.SECONDS);
            assertEquals(didStart, cancelled != null, "第 " + i + " 次：启动=" + didStart + "，停止拿到子会话=" + (cancelled != null));
        }
    }

    /** 正常结束与停止并发：两边的结论一致（要么都按停止，要么都按正常结束） */
    @Test
    @Tag("stress")
    void settleAndStopAgree() throws Exception {
        for (int i = 0; i < 2000; i++) {
            final TaskRunState s = new TaskRunState();
            s.start(() -> false, TaskRunStateTest::session);
            final CountDownLatch go = new CountDownLatch(1);

            Future<Boolean> settledAsStopped = pool.submit(() -> {
                go.await();
                return s.settle(() -> false);
            });
            Future<Boolean> frozen = pool.submit(() -> {
                go.await();
                return s.stop(FAILURE, "cancelled");
            });
            go.countDown();

            assertEquals(settledAsStopped.get(5, TimeUnit.SECONDS), frozen.get(5, TimeUnit.SECONDS), "第 " + i + " 次");
        }
    }
}
