package features.ai.harness.all;

import features.ai.harness.all.HarnessHostContractTest.ManualExecutor;
import features.ai.harness.all.HarnessHostContractTest.RecordingSink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.AgentSessionProvider;
import org.noear.solon.ai.agent.react.intercept.HITL;
import org.noear.solon.ai.agent.react.intercept.HITLTask;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.agent.session.SessionRuns;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.host.HarnessHost;
import org.noear.solon.ai.harness.host.HostRun;
import org.noear.solon.ai.harness.host.RunOutcome;
import org.noear.solon.ai.harness.host.RunPrep;
import org.noear.solon.ai.harness.host.RunSink;
import org.noear.solon.ai.harness.inbox.ProgramRound;
import org.noear.solon.ai.harness.inbox.Rendered;
import org.noear.solon.ai.harness.inbox.RoundResult;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.RejectReason;
import org.noear.solon.ai.harness.session.SessionOwnership;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class HarnessHostProgramAdmissionTest {
    @TempDir
    Path tmp;

    private final AgentSession session = InMemoryAgentSession.of("session");
    private final ManualExecutor executor = new ManualExecutor();
    private final RecordingSink sink = new RecordingSink();
    private final AtomicInteger admitted = new AtomicInteger();
    private final AtomicInteger returned = new AtomicInteger();

    private HarnessEngine engine(AgentSessionProvider provider, SessionOwnership ownership) throws Exception {
        return HarnessEngine.of(Files.createDirectories(tmp.resolve("ws")).toString(), tmp.resolve("home").toString())
                .sessionProvider(provider).sessionOwnership(ownership)
                .programSweepIntervalMs(0).build();
    }

    private HarnessHost.Builder host(HarnessEngine engine) {
        return HarnessHost.builder().engines(tenant -> engine).executor(executor).sink(sink);
    }

    private CompletableFuture<RoundResult> dispatch(HarnessHost.Builder host, HarnessEngine engine) {
        assertEquals(1, host.build().warmup(Collections.singletonList("tenant")));
        return engine.submitProgram(session, ProgramRound.of("program", () -> Rendered.of(
                HarnessInput.ofProgram(session, "program prompt", "program"))
                .onAdmitted(admitted::incrementAndGet).onReturned(returned::incrementAndGet)));
    }

    private RoundResult assertSettled(CompletableFuture<RoundResult> future, RoundResult.Reason reason, String cause)
            throws Exception {
        RoundResult result = future.get(1, TimeUnit.SECONDS);
        assertEquals(reason, result.getReason());
        assertEquals(cause, result.getDropCause());
        assertFalse(result.isStarted());
        assertEquals(0, admitted.get());
        assertEquals(1, returned.get());
        assertTrue(sink.admittedInputs.isEmpty());
        assertTrue(sink.started.isEmpty());
        assertTrue(sink.outcomes.isEmpty());
        assertTrue(executor.tasks.isEmpty());
        return result;
    }

    @Test
    void missingSessionSettlesWithoutSweepOrCreatingSession() throws Exception {
        AtomicInteger creates = new AtomicInteger();
        HarnessEngine engine = engine((id, parentId, create) -> {
            if (create) {
                creates.incrementAndGet();
            }
            return null;
        }, SessionOwnership.LOCAL);
        try {
            CompletableFuture<RoundResult> result = dispatch(host(engine), engine);
            assertTrue(executor.runNext(5_000));
            assertSettled(result, RoundResult.Reason.DROPPED, "rejected:session_not_found");
            assertEquals(0, creates.get());
            assertEquals(Collections.singletonList(RejectReason.SESSION_NOT_FOUND), sink.rejectedReasons);
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void ownerRejectionSettlesWithoutSweepOrLoadingSession() throws Exception {
        AtomicInteger lookups = new AtomicInteger();
        SessionOwnership ownership = new SessionOwnership() {
            @Override
            public boolean tryAcquire(String sessionId) {
                return false;
            }

            @Override
            public String ownerOf(String sessionId) {
                return "other-node";
            }

            @Override
            public void release(String sessionId) {
            }
        };
        HarnessEngine engine = engine((id, parentId, create) -> {
            lookups.incrementAndGet();
            return session;
        }, ownership);
        try {
            CompletableFuture<RoundResult> result = dispatch(host(engine), engine);
            assertTrue(executor.runNext(5_000));
            assertSettled(result, RoundResult.Reason.DROPPED, "rejected:not_owner");
            assertEquals(0, lookups.get());
            assertEquals(Collections.singletonList("other-node"), sink.notOwners);
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void decoratorFailureSettlesWithoutSweepAndPumpsNextItem() throws Exception {
        HarnessEngine engine = engine((id, parentId, create) -> session, SessionOwnership.LOCAL);
        IllegalStateException failure = new IllegalStateException("decorator failed");
        HarnessHost.Builder host = host(engine).input((tenant, input) -> {
            throw failure;
        });
        try {
            CompletableFuture<RoundResult> result = dispatch(host, engine);
            CompletableFuture<RoundResult> next = engine.submitProgram(session, ProgramRound.of("next", () -> null));
            assertSame(failure, assertThrows(IllegalStateException.class, () -> executor.runNext(5_000)));
            assertSame(failure, assertSettled(result, RoundResult.Reason.FAILED, "not_started").getError());
            assertEquals("stale", next.get(1, TimeUnit.SECONDS).getDropCause(), "无需巡检即可续发队首");
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void programInvalidatedDuringSubscriptionInitFinishesWithoutOpening() throws Exception {
        ChatConfig model = new ChatConfig();
        model.setName("fake");
        model.setModel("fake-model");
        model.setApiUrl("http://localhost:1/v1");
        model.setApiKey("test");
        HarnessEngine engine = HarnessEngine.of(Files.createDirectories(tmp.resolve("ws")).toString(), tmp.resolve("home").toString())
                .sessionProvider((id, parentId, create) -> session)
                .modelAdd(model).defaultModel("fake").programSweepIntervalMs(0).build();
        AtomicInteger initializations = new AtomicInteger();
        AtomicInteger reasonStarts = new AtomicInteger();
        RecordingSink recording = new RecordingSink() {
            @Override
            public RunSink open(HostRun run) {
                super.open(run);
                return new RunSink() {
                    @Override
                    public void prepare(RunPrep prep) {
                        prep.request().options(o -> {
                            // 这里只在订阅内初始化：Host 最后检查和 Inbox canOpen 已通过，attach 尚未发生。
                            initializations.incrementAndGet();
                            engine.clearPendingPrograms(session);
                            session.getContext().put(HITL.PENDING_TASKS, Collections.singletonList(
                                    new HITLTask("other-call", "other-tool", Collections.emptyMap(), "另一轮的审批")));
                        });
                    }

                    @Override
                    public void finished(RunOutcome outcome) {
                        runFinished(run, outcome);
                    }
                };
            }
        };
        HarnessHost host = host(engine).sink(recording).build();
        try {
            assertEquals(1, host.warmup(Collections.singletonList("tenant")));
            int generation = SessionRuns.cancelCount(session);
            CompletableFuture<RoundResult> future = engine.submitProgram(session, ProgramRound.of("program", () ->
                    Rendered.of(HarnessInput.ofProgram(session, "program prompt", "program"))
                            .onAdmitted(admitted::incrementAndGet).onReturned(returned::incrementAndGet)
                            .onReasonStart(trace -> reasonStarts.incrementAndGet())));
            assertTrue(executor.runNext(5_000), "派发任务应受理并安排开流");
            assertEquals(1, admitted.get());
            assertEquals(1, recording.started.size());
            assertFalse(future.isDone());
            assertTrue(executor.runNext(5_000), "执行开流任务");

            assertEquals(1, initializations.get());
            assertEquals(0, reasonStarts.get());
            assertEquals(1, returned.get());
            RoundResult result = future.get(1, TimeUnit.SECONDS);
            assertEquals(RoundResult.Reason.CANCELLED, result.getReason());
            assertEquals("cleared", result.getDropCause());
            assertFalse(result.isStarted());
            assertEquals(recording.started, recording.finished);
            assertEquals(1, recording.outcomes.size());
            RunOutcome outcome = recording.outcomes.get(0);
            assertEquals(RunOutcome.End.CANCELLED, outcome.getEnd());
            assertEquals(RunOutcome.CancelCause.CANCEL_STREAM, outcome.getCancelCause());
            assertFalse(outcome.isStreamOpened());
            assertNull(outcome.getError());
            assertEquals(0L, outcome.getUsage().getElapsedMs());
            assertTrue(outcome.getHitlCards().isEmpty());
            assertTrue(recording.hitls.isEmpty(), "未开流的旧程序轮不应推送会话当前的审批卡");
            assertTrue(recording.events.isEmpty());
            assertEquals(generation, SessionRuns.cancelCount(session));
            assertFalse(engine.status(session).isAdmitting());
            assertFalse(engine.status(session).isBusy());
            assertTrue(engine.status(session).hasPendingHitl(), "不能清掉另一轮的卡");
            assertEquals(0, engine.getActiveRunCount());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void shutdownReturnsOfferedTicketOnceEvenIfHostRunsLate() throws Exception {
        HarnessEngine engine = engine((id, parentId, create) -> null, SessionOwnership.LOCAL);
        try {
            CompletableFuture<RoundResult> future = dispatch(host(engine), engine);
            Runnable delayed = executor.tasks.poll(5, TimeUnit.SECONDS);
            assertNotNull(delayed);
            engine.shutdown();
            RoundResult closed = assertSettled(future, RoundResult.Reason.CANCELLED, "closed");
            delayed.run();
            assertSame(closed, assertSettled(future, RoundResult.Reason.CANCELLED, "closed"));
        } finally {
            engine.shutdown();
        }
    }
}
