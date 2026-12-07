package org.noear.solon.ai.harness;

import features.ai.harness.i18n.HarnessFixtures;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.harness.inbox.ProgramRound;
import org.noear.solon.ai.harness.inbox.Rendered;
import org.noear.solon.ai.harness.inbox.RoundResult;
import org.noear.solon.ai.harness.input.BusyPolicy;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.InputOutcome;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 有界、确定性 M6 子集：仅以程序条目模拟混合负载，不创建/结束 TaskTalent 子任务实体，故不是完整 S2。
 * 可复跑：mvn -o -pl solon-ai-harness-core -Dtest=ProgramInboxLoadStressTest test
 */
@Tag("stress")
class ProgramInboxLoadStressTest {
    private static final int SESSIONS = 8;
    private static final int ROUNDS_PER_SESSION = 12;
    private static final int TIMEOUT_SECONDS = 5;

    @TempDir
    Path workspace;

    @Test
    void boundedProgramLoadInterleavesUserAdmissionsAndAccountsForEveryEntry() throws Exception {
        HarnessEngine engine = HarnessFixtures.engine(workspace);
        BlockingQueue<HarnessInput> dispatched = new LinkedBlockingQueue<>();
        Map<String, Integer> nextBySession = new HashMap<>();
        List<CompletableFuture<RoundResult>> futures = new ArrayList<>();
        engine.addProgramDispatcher("load-test", null, dispatched::add);
        try {
            List<InputOutcome> heldUsers = new ArrayList<>();
            for (int s = 0; s < SESSIONS; s++) {
                AgentSession session = engine.getSession("load-" + s);
                nextBySession.put(session.getSessionId(), 0);
                InputOutcome user = engine.handle(HarnessInput.of(session, "user-holds-" + s));
                assertEquals(InputOutcome.Kind.TASK, user.getKind());
                heldUsers.add(user);
                for (int r = 0; r < ROUNDS_PER_SESSION; r++) {
                    String text = "program-" + s + "-" + r;
                    CompletableFuture<RoundResult> future = engine.submitProgram(session, round(session, text));
                    assertFalse(future.isDone(), "用户 TASK 持有会话时程序条目应排队");
                    futures.add(future);
                }
            }
            // 释放用户轮次后，逐个接受全部模拟的程序条目；队列深度、future 数均有固定上界。
            for (InputOutcome user : heldUsers) {
                user.discard();
            }
            for (int i = 0; i < SESSIONS * ROUNDS_PER_SESSION; i++) {
                HarnessInput input = take(dispatched);
                String sessionId = input.getSession().getSessionId();
                int sequence = nextBySession.computeIfPresent(sessionId, (id, next) -> next + 1);
                assertEquals(sessionId.replace("load-", "program-") + "-" + (sequence - 1), input.getText());
                InputOutcome admitted = engine.handle(input);
                assertEquals(InputOutcome.Kind.TASK, admitted.getKind());
                admitted.discard();
            }
            nextBySession.values().forEach(count -> assertEquals(ROUNDS_PER_SESSION, count.intValue()));
            assertEquals(SESSIONS * ROUNDS_PER_SESSION, futures.size());
            for (CompletableFuture<RoundResult> future : futures) {
                assertEquals(RoundResult.Reason.CANCELLED, result(future).getReason());
            }
            assertTrue(dispatched.isEmpty(), "不能残留未消费的派发输入");
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void drainsTenQueuedEntriesPerSessionAcrossOneThousandSessions() throws Exception {
        int sessionCount = 1_000;
        int depth = 10;
        int releaseBatch = 16;
        HarnessEngine engine = HarnessFixtures.builder(workspace).programMaxQueuedPerSession(depth)
                .admissionTimeoutMs(120_000L).programSweepIntervalMs(0).build();
        BlockingQueue<HarnessInput> dispatched = new LinkedBlockingQueue<>();
        List<InputOutcome> holds = new ArrayList<>();
        List<List<CompletableFuture<RoundResult>>> results = new ArrayList<>();
        Map<String, Integer> indexes = new HashMap<>();
        int[] next = new int[sessionCount];
        engine.addProgramDispatcher("depth-test", null, dispatched::add);
        try {
            for (int i = 0; i < sessionCount; i++) {
                AgentSession session = engine.getSession("depth-" + i);
                indexes.put(session.getSessionId(), i);
                InputOutcome hold = engine.handle(HarnessInput.ofUser(session, "hold"));
                assertEquals(InputOutcome.Kind.TASK, hold.getKind());
                holds.add(hold);
                List<CompletableFuture<RoundResult>> items = new ArrayList<>();
                results.add(items);
                for (int j = 0; j < depth; j++) {
                    items.add(engine.submitProgram(session, round(session, "depth-" + i + ":" + j)));
                }
                if (i == 0) {
                    assertEquals("overflow", result(engine.submitProgram(session, round(session, "overflow"))).getDropCause());
                }
            }
            assertTrue(dispatched.isEmpty(), "用户占位期间不应派发");
            assertTrue(results.stream().flatMap(List::stream).noneMatch(CompletableFuture::isDone),
                    "全部 10,000 条必须同时处于待结算状态");

            // 所有会话先排满；分批释放用户占位，不把并发执行池饱和混入 FIFO 验证。
            for (int start = 0; start < sessionCount; start += releaseBatch) {
                int end = Math.min(start + releaseBatch, sessionCount);
                for (int i = start; i < end; i++) {
                    holds.get(i).discard();
                }
                for (int n = 0; n < (end - start) * depth; n++) {
                    HarnessInput input = take(dispatched);
                    int i = indexes.get(input.getSession().getSessionId());
                    assertTrue(i >= start && i < end, "不能抢跑尚未释放的会话");
                    int seq = next[i]++;
                    assertTrue(seq < depth, "同会话重复派发");
                    assertEquals("depth-" + i + ":" + seq, input.getText());
                    InputOutcome admitted = engine.handle(input);
                    assertEquals(InputOutcome.Kind.TASK, admitted.getKind());
                    // 验证已经受理的占位，而不是正在排队的程序输入，会拦截抢先输入。
                    if (seq == 0) {
                        InputOutcome competing = engine.handle(HarnessInput.ofUser(input.getSession(), "competing")
                                .whenBusy(BusyPolicy.REJECT));
                        assertEquals(InputOutcome.Kind.REJECTED, competing.getKind());
                        assertEquals("busy", competing.getRejectReason().code());
                    }
                    admitted.discard();
                    RoundResult settled = result(results.get(i).get(seq));
                    assertEquals(RoundResult.Reason.CANCELLED, settled.getReason());
                    assertEquals("discarded", settled.getDropCause());
                }
                for (int i = start; i < end; i++) {
                    assertEquals(depth, next[i]);
                }
            }
            assertTrue(dispatched.isEmpty());
            assertFalse(engine.programInbox().hasWork(), "没有排队、派发或在途条目残留");
        } finally {
            engine.shutdown();
            holds.forEach(InputOutcome::discard);
        }
    }

    @Test
    void shutdownDuringQueuedLoadCompletesPendingAndRejectsSubsequentOffers() throws Exception {
        HarnessEngine engine = HarnessFixtures.engine(workspace);
        BlockingQueue<HarnessInput> dispatched = new LinkedBlockingQueue<>();
        engine.addProgramDispatcher("close-test", null, dispatched::add);
        try {
            AgentSession session = engine.getSession("close-load");
            InputOutcome held = engine.handle(HarnessInput.of(session, "hold admission"));
            assertEquals(InputOutcome.Kind.TASK, held.getKind());
            List<CompletableFuture<RoundResult>> pending = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                pending.add(engine.submitProgram(session, round(session, "pending-" + i)));
            }
            engine.shutdown();
            for (CompletableFuture<RoundResult> future : pending) {
                assertEquals("closed", result(future).getDropCause());
            }
            assertEquals("closed", result(engine.submitProgram(session, round(session, "after-close"))).getDropCause());
            held.discard();
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void shutdownDuringDispatchSettlesBothSessionsAndDispatchWorkerExits() throws Exception {
        HarnessEngine engine = HarnessFixtures.engine(workspace);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> worker = new AtomicReference<>();
        engine.addProgramDispatcher("close-in-flight", null, input -> {
            worker.set(Thread.currentThread());
            entered.countDown();
            try {
                release.await(TIMEOUT_SECONDS * 2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            AgentSession dispatching = engine.getSession("close-dispatching");
            CompletableFuture<RoundResult> inFlight = engine.submitProgram(dispatching, round(dispatching, "in-flight"));
            assertTrue(entered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "已进入派发器但还未受理");
            AgentSession busy = engine.getSession("close-busy");
            InputOutcome user = engine.handle(HarnessInput.of(busy, "user"));
            assertEquals(InputOutcome.Kind.TASK, user.getKind());
            CompletableFuture<RoundResult> queued = engine.submitProgram(busy, round(busy, "queued"));
            try {
                engine.shutdown();
                assertEquals("closed", result(inFlight).getDropCause());
                assertEquals("closed", result(queued).getDropCause());
            } finally {
                release.countDown();
                user.discard();
            }
            worker.get().join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
            assertFalse(worker.get().isAlive(), "已返回的派发回调不应留下工作线程");
        } finally {
            release.countDown();
            engine.shutdown();
        }
    }

    @Test
    void dispatchRejectionRetriesBoundedlyAndReturnsEachProgramEntry() throws Exception {
        HarnessEngine engine = HarnessFixtures.engine(workspace);
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger returned = new AtomicInteger();
        engine.addProgramDispatcher("fault-test", null, input -> {
            attempts.incrementAndGet();
            throw new RejectedExecutionException("deterministic local rejection");
        });
        try {
            AgentSession session = engine.getSession("dispatch-fault");
            CompletableFuture<RoundResult> future = engine.submitProgram(session, ProgramRound.of("fault-test", () ->
                    Rendered.of(HarnessInput.ofProgram(session, "fault-injected", "fault-test"))
                            .onReturned(returned::incrementAndGet)));
            RoundResult result = result(future);
            assertEquals(RoundResult.Reason.FAILED, result.getReason());
            assertEquals("dispatch_rejected", result.getDropCause());
            assertEquals(3, attempts.get(), "实现的 MAX_ATTEMPTS=3 应限制重试次数");
            assertEquals(3, returned.get(), "每次派发尝试领取内容必须恰好归还一次");
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void rejectionAndMissingHandleRecoverWithoutAdmittingOldTickets() throws Exception {
        HarnessEngine engine = HarnessFixtures.builder(workspace)
                .programDispatchTimeoutMs(800).programSweepIntervalMs(20).build();
        BlockingQueue<HarnessInput> expired = new LinkedBlockingQueue<>();
        BlockingQueue<HarnessInput> ready = new LinkedBlockingQueue<>();
        Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();
        Map<String, AtomicInteger> returned = new ConcurrentHashMap<>();
        List<CompletableFuture<RoundResult>> futures = new ArrayList<>();
        engine.addProgramDispatcher("fault-mix", null, input -> {
            if (attempts.computeIfAbsent(input.getText(), k -> new AtomicInteger()).incrementAndGet() == 1) {
                if (input.getText().startsWith("reject-")) {
                    throw new RejectedExecutionException("local injection");
                }
                // 宿主收到但不调用 handle；等下一张票据出现后再使用旧票据。
                expired.add(input);
            } else {
                ready.add(input);
            }
        });
        try {
            for (int i = 0; i < SESSIONS; i++) {
                AgentSession session = engine.getSession("fault-mix-" + i);
                String text = (i % 2 == 0 ? "reject-" : "late-") + i;
                AtomicInteger returns = new AtomicInteger();
                returned.put(text, returns);
                futures.add(engine.submitProgram(session, ProgramRound.of("fault-mix", () ->
                        Rendered.of(HarnessInput.ofProgram(session, text, "fault-mix"))
                                .onReturned(returns::incrementAndGet))));
            }
            Map<String, HarnessInput> oldTickets = new ConcurrentHashMap<>();
            for (int i = 0; i < SESSIONS / 2; i++) {
                HarnessInput input = take(expired);
                oldTickets.put(input.getText(), input);
            }
            for (int i = 0; i < SESSIONS; i++) {
                HarnessInput input = take(ready);
                if (input.getText().startsWith("late-")) {
                    HarnessInput oldTicket = oldTickets.remove(input.getText());
                    assertNotNull(oldTicket);
                    assertEquals(InputOutcome.Kind.IGNORED, engine.handle(oldTicket).getKind());
                }
                InputOutcome outcome = engine.handle(input);
                assertEquals(InputOutcome.Kind.TASK, outcome.getKind());
                outcome.discard();
            }
            for (CompletableFuture<RoundResult> future : futures) {
                RoundResult terminal = result(future);
                assertEquals(RoundResult.Reason.CANCELLED, terminal.getReason());
                assertEquals("discarded", terminal.getDropCause());
            }
            assertEquals(SESSIONS, attempts.size());
            attempts.values().forEach(count -> assertEquals(2, count.get()));
            returned.values().forEach(count -> assertEquals(2, count.get()));
            assertTrue(expired.isEmpty());
            assertTrue(oldTickets.isEmpty());
            assertTrue(ready.isEmpty());
        } finally {
            engine.shutdown();
        }
    }

    private static ProgramRound round(AgentSession session, String text) {
        return ProgramRound.of("load-test", () -> Rendered.of(HarnessInput.ofProgram(session, text, "load-test")));
    }

    private static HarnessInput take(BlockingQueue<HarnessInput> dispatched) throws InterruptedException {
        HarnessInput input = dispatched.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertNotNull(input, "等待派发超时");
        return input;
    }

    private static RoundResult result(CompletableFuture<RoundResult> future) throws Exception {
        return future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }
}
