package org.noear.solon.ai.harness;

import com.sun.net.httpserver.HttpServer;
import features.ai.harness.i18n.HarnessFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.agent.session.SessionRuns;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.harness.command.builtin.ClearCommand;
import org.noear.solon.ai.harness.inbox.ProgramRound;
import org.noear.solon.ai.harness.inbox.Rendered;
import org.noear.solon.ai.harness.inbox.RoundResult;
import org.noear.solon.ai.harness.input.BusyPolicy;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.session.SessionOwnership;
import reactor.core.Disposables;
import org.noear.solon.ai.harness.input.InputOutcome;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProgramInboxTest {
    @TempDir Path workspace;
    private final BlockingQueue<HarnessInput> dispatched = new LinkedBlockingQueue<>();
    private HarnessEngine engine;
    private AgentSession session;

    @BeforeEach
    void setup() {
        engine = HarnessFixtures.engine(workspace);
        session = engine.getSession("program-inbox");
    }

    @AfterEach
    void shutdown() {
        engine.shutdown();
    }

    @Test
    void skippedUnclaimedRoundDoesNotRenderOrBlockLaterRounds() throws Exception {
        AtomicInteger renders = new AtomicInteger();
        ProgramRound round = ProgramRound.of("test", () -> {
            renders.incrementAndGet();
            return Rendered.of(HarnessInput.ofProgram(session, "unclaimed", "test"));
        }).whenUnclaimed(ProgramRound.WhenUnclaimed.SKIP);
        assertEquals(RoundResult.Reason.DROPPED, result(engine.submitProgram(session, round)).getReason());
        assertEquals(0, renders.get());

        watchDispatch();
        CompletableFuture<RoundResult> accepted = engine.submitProgram(session, round("next"));
        accept("next").discard();
        assertEquals(RoundResult.Reason.CANCELLED, result(accepted).getReason());
    }

    @Test
    void userAdmissionWinsOverPendingDispatch() throws Exception {
        watchDispatch();
        AtomicInteger returns = new AtomicInteger();
        ProgramRound round = ProgramRound.of("test", () -> Rendered.of(HarnessInput.ofProgram(session, "program", "test"))
                .onReturned(returns::incrementAndGet)).whenBusy(ProgramRound.WhenBusy.DROP);
        CompletableFuture<RoundResult> future = engine.submitProgram(session, round);
        HarnessInput program = take();
        InputOutcome user = engine.handle(HarnessInput.of(session, "user"));
        try {
            assertEquals(InputOutcome.Kind.TASK, user.getKind());
            assertEquals(InputOutcome.Kind.REJECTED, engine.handle(program).getKind());
            assertEquals(RoundResult.Reason.DROPPED, result(future).getReason());
            assertEquals(1, returns.get());
        } finally {
            user.discard();
        }
    }

    @Test
    void busyDropCompletesWithoutRendering() throws Exception {
        watchDispatch();
        InputOutcome user = engine.handle(HarnessInput.of(session, "user"));
        try {
            assertEquals(InputOutcome.Kind.TASK, user.getKind());
            CompletableFuture<RoundResult> future = engine.submitProgram(session,
                    round("must not dispatch").whenBusy(ProgramRound.WhenBusy.DROP));
            assertTrue(future.isDone());
            assertEquals(RoundResult.Reason.DROPPED, result(future).getReason());
            assertTrue(dispatched.isEmpty());
        } finally {
            user.discard();
        }
    }

    @Test
    void queuedRoundsFollowFifoAndOnlyQueuedRoundsCoalesce() throws Exception {
        watchDispatch();
        CompletableFuture<RoundResult> first = engine.submitProgram(session, round("first").coalesce("notice"));
        InputOutcome firstRequest = accept("first");
        CompletableFuture<RoundResult> second = engine.submitProgram(session, round("second").coalesce("notice"));
        CompletableFuture<RoundResult> coalesced = engine.submitProgram(session, round("not dispatched").coalesce("notice"));
        CompletableFuture<RoundResult> last = engine.submitProgram(session, round("last"));
        assertFalse(second.isDone());
        assertTrue(dispatched.isEmpty());

        firstRequest.discard();
        assertEquals(RoundResult.Reason.CANCELLED, result(first).getReason());
        accept("second").discard();
        assertEquals(RoundResult.Reason.CANCELLED, result(second).getReason());
        assertEquals(RoundResult.Reason.CANCELLED, result(coalesced).getReason());
        accept("last").discard();
        assertEquals(RoundResult.Reason.CANCELLED, result(last).getReason());
    }

    @Test
    void ticketIsSingleUseEvenAfterDiscard() throws Exception {
        watchDispatch();
        CompletableFuture<RoundResult> future = engine.submitProgram(session, round("single use"));
        HarnessInput input = take();
        InputOutcome admitted = engine.handle(input);
        assertEquals(InputOutcome.Kind.TASK, admitted.getKind());
        admitted.discard();
        assertEquals(RoundResult.Reason.CANCELLED, result(future).getReason());
        assertEquals(InputOutcome.Kind.IGNORED, engine.handle(input).getKind());
    }

    @Test
    void staleAfterDispatchDoesNotOpenATaskAndReturnsClaim() throws Exception {
        watchDispatch();
        AtomicBoolean valid = new AtomicBoolean(true);
        AtomicInteger returns = new AtomicInteger();
        CompletableFuture<RoundResult> future = engine.submitProgram(session, ProgramRound.of("test", () ->
                Rendered.of(HarnessInput.ofProgram(session, "stale", "test"))
                        .stillValid(valid::get).onReturned(returns::incrementAndGet)));
        HarnessInput input = take();
        valid.set(false);
        assertEquals(InputOutcome.Kind.IGNORED, engine.handle(input).getKind());
        assertEquals(RoundResult.Reason.DROPPED, result(future).getReason());
        assertEquals(1, returns.get());
    }

    @Test
    void shutdownSettlesPendingAndInvalidatesInFlightDispatch() throws Exception {
        watchDispatch();
        CompletableFuture<RoundResult> inFlight = engine.submitProgram(session, round("in flight"));
        take();
        CompletableFuture<RoundResult> queued = engine.submitProgram(session, round("queued"));
        engine.shutdown();
        assertEquals(RoundResult.Reason.CANCELLED, result(inFlight).getReason());
        assertEquals(RoundResult.Reason.CANCELLED, result(queued).getReason());
        assertEquals(RoundResult.Reason.CANCELLED, result(engine.submitProgram(session, round("closed"))).getReason());
        assertTrue(dispatched.isEmpty());
    }

    @Test
    void interruptWhileRenderingReturnsClaimWithoutDispatching() throws Exception {
        watchDispatch();
        CountDownLatch rendering = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger returned = new AtomicInteger();
        CompletableFuture<RoundResult> inFlight = engine.submitProgram(session, ProgramRound.of("test", () -> {
            rendering.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("renderer was not released");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return Rendered.of(HarnessInput.ofProgram(session, "old", "test")).onReturned(returned::incrementAndGet);
        }));
        try {
            assertTrue(rendering.await(5, TimeUnit.SECONDS));
            CompletableFuture<RoundResult> queued = engine.submitProgram(session, round("queued"));
            engine.interrupt(session, InterruptMode.INTERRUPT_ALL);
            assertEquals(RoundResult.Reason.CANCELLED, result(queued).getReason());
        } finally {
            release.countDown();
        }
        assertEquals(RoundResult.Reason.CANCELLED, result(inFlight).getReason());
        assertEquals(1, returned.get());
        assertTrue(dispatched.isEmpty());
        CompletableFuture<RoundResult> next = engine.submitProgram(session, round("new"));
        accept("new").discard();
        assertEquals(RoundResult.Reason.CANCELLED, result(next).getReason());
    }

    @Test
    void discardRacingWithOfferNeverLosesDispatchWithoutSweep() throws Exception {
        engine.shutdown();
        engine = HarnessFixtures.builder(workspace).programSweepIntervalMs(0).build();
        session = engine.getSession("discard-race");
        watchDispatch();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 200; i++) {
                InputOutcome user = engine.handle(HarnessInput.of(session, "user"));
                assertEquals(InputOutcome.Kind.TASK, user.getKind());
                CyclicBarrier start = new CyclicBarrier(2);
                ProgramRound round = round("program " + i);
                Future<CompletableFuture<RoundResult>> offered = executor.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return engine.submitProgram(session, round);
                });
                Future<?> discarded = executor.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    user.discard();
                    return null;
                });
                discarded.get(5, TimeUnit.SECONDS);
                accept("program " + i).discard();
                assertEquals(RoundResult.Reason.CANCELLED, result(offered.get(5, TimeUnit.SECONDS)).getReason());
            }
            assertTrue(dispatched.isEmpty());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void clearInvalidatesOfferedTicketAndQueuedItems() throws Exception {
        watchDispatch();
        CompletableFuture<RoundResult> offered = engine.submitProgram(session, round("offered"));
        HarnessInput ticket = take();
        CompletableFuture<RoundResult> queued = engine.submitProgram(session, round("queued"));
        engine.getCommandRegistry().register(new ClearCommand());
        assertEquals(InputOutcome.Kind.REPLY, engine.handle(HarnessInput.of(session, "/clear")).getKind());
        assertEquals("cleared", result(offered).getDropCause());
        assertEquals("cleared", result(queued).getDropCause());
        assertEquals(InputOutcome.Kind.IGNORED, engine.handle(ticket).getKind());
    }

    @Test
    void removingSessionCancelsAdmittedButNotYetOpenedRound() throws Exception {
        watchDispatch();
        AtomicInteger returned = new AtomicInteger();
        CompletableFuture<RoundResult> admitted = engine.submitProgram(session, ProgramRound.of("test", () ->
                Rendered.of(HarnessInput.ofProgram(session, "admitted", "test")).onReturned(returned::incrementAndGet)));
        InputOutcome outcome = accept("admitted");
        CompletableFuture<RoundResult> queued = engine.submitProgram(session, round("queued"));
        engine.removeSession(session.getSessionId());
        assertEquals("removed", result(admitted).getDropCause());
        assertEquals("removed", result(queued).getDropCause());
        assertTrue(outcome.getRequest().stream().collectList().block(Duration.ofSeconds(5)).isEmpty(),
                "删除之后旧 TASK 即使被宿主订阅也不能开轮");
        outcome.discard();
        assertEquals(1, returned.get());
        assertEquals(RoundResult.Reason.CANCELLED, result(engine.submitProgram(session, round("removed"))).getReason());
    }

    @Test
    void timedOutTicketCannotClaimItsReplacement() throws Exception {
        engine.shutdown();
        engine = HarnessFixtures.builder(workspace).programDispatchTimeoutMs(500)
                .programSweepIntervalMs(20).build();
        session = engine.getSession("timeout");
        watchDispatch();
        AtomicInteger returns = new AtomicInteger();
        CompletableFuture<RoundResult> future = engine.submitProgram(session, ProgramRound.of("test", () ->
                Rendered.of(HarnessInput.ofProgram(session, "retry", "test"))
                        .onReturned(returns::incrementAndGet)));
        HarnessInput expired = take();
        HarnessInput retry = take();
        assertEquals(InputOutcome.Kind.IGNORED, engine.handle(expired).getKind());
        InputOutcome accepted = engine.handle(retry);
        assertEquals(InputOutcome.Kind.TASK, accepted.getKind());
        assertEquals(1, returns.get());
        accepted.discard();
        assertEquals(RoundResult.Reason.CANCELLED, result(future).getReason());
        assertEquals(2, returns.get(), "每次领取单独退回一次");
    }

    @Test
    void permanentlyRejectedDispatcherHasBoundedRetries() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger returns = new AtomicInteger();
        engine.addProgramDispatcher("rejecting", null, input -> {
            attempts.incrementAndGet();
            throw new RejectedExecutionException("test rejection");
        });
        CompletableFuture<RoundResult> future = engine.submitProgram(session, ProgramRound.of("test", () ->
                Rendered.of(HarnessInput.ofProgram(session, "retry", "test"))
                        .onReturned(returns::incrementAndGet)));
        assertEquals(RoundResult.Reason.FAILED, result(future).getReason());
        assertEquals(3, attempts.get());
        assertEquals(3, returns.get());
    }

    @Test
    void headlessRoundRunsThroughHandleAndSettlesAfterModelResponse() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                calls.incrementAndGet();
                byte[] response = ("{\"id\":\"one\",\"object\":\"chat.completion\",\"model\":\"test\",\"choices\":["
                        + "{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"program answer\"},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(response);
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            ChatConfig model = new ChatConfig();
            model.setName("program-test");
            model.setModel("test");
            model.setApiKey("test");
            model.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
            engine.shutdown();
            engine = HarnessFixtures.builder(workspace).modelAdd(model).defaultModel(model.getName()).build();
            session = engine.getSession("headless");
            RoundResult outcome = result(engine.submitProgram(session, round("headless request")));
            assertEquals(RoundResult.Reason.COMPLETED, outcome.getReason(), () -> String.valueOf(outcome.getError()));
            assertTrue(outcome.isStarted());
            assertEquals("program answer", outcome.getFinalText());
            assertEquals(1, calls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void shutdownDuringHeadlessModelRequestSettlesRoundAndReleasesSessionState() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch requestEntered = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            requestEntered.countDown();
            try {
                releaseServer.await(8, TimeUnit.SECONDS);
                byte[] response = ("{\"id\":\"one\",\"object\":\"chat.completion\",\"model\":\"test\",\"choices\":["
                        + "{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"late answer\"},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(response);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        ExecutorService subscriber = daemonExecutor();
        try {
            ChatConfig model = new ChatConfig();
            model.setName("program-test");
            model.setModel("test");
            model.setApiKey("test");
            model.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
            engine.shutdown();
            engine = HarnessFixtures.builder(workspace).modelAdd(model).defaultModel(model.getName()).build();
            session = engine.getSession("headless-shutdown");
            watchDispatch();
            CompletableFuture<RoundResult> future = engine.submitProgram(session, round("shutdown while requesting"));
            HarnessInput input = take();
            InputOutcome outcome = engine.handle(input);
            assertEquals(InputOutcome.Kind.TASK, outcome.getKind());
            Future<?> running = subscriber.submit(() -> outcome.getRequest().stream().blockLast(Duration.ofSeconds(8)));
            try {
                assertTrue(requestEntered.await(5, TimeUnit.SECONDS), "本地模型必须实际收到聊天 HTTP 请求");
                assertEquals(1, calls.get());
                engine.shutdown();
                assertEquals(RoundResult.Reason.CANCELLED, result(future).getReason());
                assertEquals(0, engine.getActiveRunCount());
                assertFalse(SessionRuns.isBusy(session));
                assertFalse(AdmissionGate.isAdmitting(session));
                running.get(5, TimeUnit.SECONDS);
            } finally {
                releaseServer.countDown();
            }
        } finally {
            releaseServer.countDown();
            subscriber.shutdownNow();
            server.stop(0);
        }
    }

    @Test
    void stoppedProgramKeepsSessionBusyUntilExecutionExits() throws Exception {
        watchDispatch();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<RoundResult> future = engine.submitProgram(session, ProgramRound.of("test", () ->
                Rendered.of(HarnessInput.ofProgram(session, "stopping", "test")).onReasonStart(trace -> {
                    started.countDown();
                    for (;;) {
                        try {
                            assertTrue(release.await(10, TimeUnit.SECONDS), "执行线程必须最终放行");
                            return;
                        } catch (InterruptedException ignored) {
                            stopped.countDown(); // 模拟不因中断立即退出的工具或存储。
                        }
                    }
                })));
        InputOutcome program = accept("stopping");
        ExecutorService subscriber = daemonExecutor();
        try {
            Future<?> running = subscriber.submit(() -> program.stream().blockLast(Duration.ofSeconds(15)));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(engine.interrupt(session, InterruptMode.INTERRUPT_ALL).getValue());
            assertTrue(stopped.await(5, TimeUnit.SECONDS));
            assertFalse(future.isDone(), "执行未退出，程序轮尚未收口");
            InputOutcome blocked = engine.handle(HarnessInput.of(session, "next").whenBusy(BusyPolicy.REJECT));
            assertEquals(InputOutcome.Kind.REJECTED, blocked.getKind());
            assertEquals("busy", blocked.getRejectReason().code());
            release.countDown();
            running.get(5, TimeUnit.SECONDS);
            assertEquals(RoundResult.Reason.CANCELLED, result(future).getReason());
            InputOutcome next = engine.handle(HarnessInput.of(session, "next"));
            assertEquals(InputOutcome.Kind.TASK, next.getKind());
            next.discard();
        } finally {
            release.countDown();
            subscriber.shutdownNow();
        }
    }

    @Test
    void staleLinkedDisposerDoesNotHoldRunsLockWhileWaitingForAttrs() throws Exception {
        int oldGen = SessionRuns.cancelCount(session);
        SessionRuns.cancelAll(session);
        CountDownLatch disposing = new CountDownLatch(1);
        ExecutorService executor = daemonExecutor();
        // 模拟 Attempt.attach 的锁序；失败时先退出 attrs 再 teardown，不留下互锁线程。
        try {
            Future<?> linked = executor.submit(() -> assertFalse(SessionRuns.attachLinked(session, () -> {
                disposing.countDown();
                synchronized (session.attrs()) {
                    // 联动释放需要回到会话锁。
                }
            }, oldGen)));
            synchronized (session.attrs()) {
                assertTrue(disposing.await(5, TimeUnit.SECONDS));
                Future<Boolean> attach = executor.submit(() -> SessionRuns.attach(session, Disposables.single()));
                assertTrue(attach.get(2, TimeUnit.SECONDS));
            }
            linked.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
            SessionRuns.cancelAll(session);
        }
    }

    @Test
    void renderingTimeoutSettlesBeforeRendererReturnsAndReturnsLateClaimOnce() throws Exception {
        blockedRenderer("render_timeout", () -> { });
    }

    @Test
    void removeSettlesBeforeRendererReturns() throws Exception {
        blockedRenderer("removed", () -> engine.removeSession(session.getSessionId()));
    }

    private void blockedRenderer(String cause, Runnable stop) throws Exception {
        boolean timeout = "render_timeout".equals(cause);
        engine.shutdown();
        engine = HarnessFixtures.builder(workspace).programDispatchTimeoutMs(250)
                .programSweepIntervalMs(timeout ? 10 : 0).build();
        session = engine.getSession("blocked-renderer");
        watchDispatch();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch returned = new CountDownLatch(1);
        CompletableFuture<RoundResult> future = engine.submitProgram(session, ProgramRound.of("test", () -> {
            entered.countDown();
            await(release);
            return Rendered.of(HarnessInput.ofProgram(session, "late", "test")).onReturned(returned::countDown);
        }));
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            stop.run();
            assertEquals(cause, result(future).getDropCause());
            assertTrue(dispatched.isEmpty());
        } finally {
            release.countDown();
        }
        assertTrue(returned.await(5, TimeUnit.SECONDS));
        assertTrue(dispatched.isEmpty());
    }

    @Test
    void claimedAttemptTimesOutDuringValidityCheckAndReleasesHold() throws Exception {
        engine.shutdown();
        engine = HarnessFixtures.builder(workspace).programDispatchTimeoutMs(500)
                .programSweepIntervalMs(10).build();
        session = engine.getSession("blocked-claim");
        watchDispatch();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger returned = new AtomicInteger();
        CompletableFuture<RoundResult> future = engine.submitProgram(session, ProgramRound.of("test", () ->
                Rendered.of(HarnessInput.ofProgram(session, "claimed", "test"))
                        .onReturned(returned::incrementAndGet).stillValid(() -> {
                            entered.countDown();
                            await(release);
                            return true;
                        })));
        ExecutorService executor = daemonExecutor();
        try {
            HarnessInput input = take();
            Future<InputOutcome> old = executor.submit(() -> engine.handle(input));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals("admission_timeout", result(future).getDropCause());
            InputOutcome user = engine.handle(HarnessInput.of(session, "new user"));
            try {
                assertEquals(InputOutcome.Kind.TASK, user.getKind());
                release.countDown();
                assertEquals(InputOutcome.Kind.IGNORED, old.get(5, TimeUnit.SECONDS).getKind());
                assertEquals(1, returned.get());
            } finally {
                user.discard();
            }
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void shutdownReleasesLateOwnershipAcquisition() throws Exception {
        lateOwnership(true);
    }

    @Test
    void removalReleasesLateOwnershipAcquisition() throws Exception {
        lateOwnership(false);
    }

    private void lateOwnership(boolean shutdown) throws Exception {
        engine.shutdown();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean lease = new AtomicBoolean();
        engine = HarnessFixtures.builder(workspace).sessionOwnership(new SessionOwnership() {
            @Override
            public boolean tryAcquire(String sessionId) {
                entered.countDown();
                await(release);
                lease.set(true);
                return true;
            }

            @Override
            public String ownerOf(String sessionId) {
                return null;
            }

            @Override
            public void release(String sessionId) {
                lease.set(false);
            }
        }).build();
        session = engine.getSession("late-owner");
        watchDispatch();
        CompletableFuture<RoundResult> future = engine.submitProgram(session, round("late"));
        ExecutorService executor = daemonExecutor();
        try {
            HarnessInput input = take();
            Future<InputOutcome> old = executor.submit(() -> engine.handle(input));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            if (shutdown) {
                engine.shutdown();
            } else {
                engine.removeSession(session.getSessionId());
            }
            assertEquals(shutdown ? "closed" : "removed", result(future).getDropCause());
            release.countDown();
            assertFalse(old.get(5, TimeUnit.SECONDS).getKind() == InputOutcome.Kind.TASK);
            assertFalse(lease.get());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void noticeClaimIsReturnedWhenWritingUserPromptFails() throws Exception {
        watchDispatch();
        IllegalStateException failure = new IllegalStateException("cannot store notice");
        session = new InMemoryAgentSession("faulty-notice") {
            @Override
            public void addMessage(Collection<? extends ChatMessage> messages) {
                throw failure;
            }
        };
        AtomicBoolean committed = new AtomicBoolean();
        AtomicInteger returned = new AtomicInteger();
        CompletableFuture<RoundResult> future = engine.submitProgram(session, ProgramRound.of("notice", () ->
                Rendered.of(HarnessInput.ofProgram(session, "task notice", "notice"))
                        .onReasonStart(trace -> committed.set(true)).onReturned(returned::incrementAndGet)));
        assertThrows(RuntimeException.class, () -> accept("task notice").stream().blockLast(Duration.ofSeconds(5)));
        RoundResult result = result(future);
        assertEquals(RoundResult.Reason.FAILED, result.getReason());
        assertFalse(result.isStarted());
        assertFalse(committed.get());
        assertEquals(1, returned.get());
    }

    @Test
    void ticketCannotBeSteeredEvenWhenHostDecoratorRequestsIt() throws Exception {
        watchDispatch();
        CompletableFuture<RoundResult> future = engine.submitProgram(session, round("old"));
        HarnessInput ticket = take();
        engine.clearPendingPrograms(session);
        assertEquals("cleared", result(future).getDropCause());
        HarnessInput decorated = ticket.copyFor(session).whenBusy(BusyPolicy.STEER);
        assertEquals(BusyPolicy.REJECT, decorated.getWhenBusy(), "宿主必须进入 handle 而不是 trySteer");
        assertEquals(InputOutcome.Kind.IGNORED, engine.handle(decorated).getKind());
    }

    @Test
    void streamInitFailureReleasesAdmissionAndRunsHostCleanup() throws Exception {
        watchDispatch();
        CompletableFuture<RoundResult> future = engine.submitProgram(session, round("init failure"));
        InputOutcome request = accept("init failure");
        IllegalStateException failure = new IllegalStateException("init failed");
        request.getRequest().options(o -> { throw failure; });
        AtomicInteger callbacks = new AtomicInteger();
        AtomicBoolean idleInCallback = new AtomicBoolean();
        request.afterRun(() -> {
            callbacks.incrementAndGet();
            idleInCallback.set(!AdmissionGate.isAdmitting(session) && !SessionRuns.isBusy(session));
        });
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> request.stream().blockLast(Duration.ofSeconds(5))));
        assertSame(failure, result(future).getError());
        assertEquals(1, callbacks.get());
        assertTrue(idleInCallback.get());
        assertEquals(0, engine.getActiveRunCount());
    }

    @Test
    void expiredAssemblyCannotOverwriteNewUserEffectiveAgent() throws Exception {
        engine.shutdown();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        engine = HarnessFixtures.builder(workspace).admissionTimeoutMs(250L).programSweepIntervalMs(0)
                .extensionAdd(new HarnessExtension() {
                    @Override
                    public void onInput(HarnessEngine engine, HarnessInput input) {
                        if (input.isProgram()) {
                            entered.countDown();
                            await(release);
                        }
                    }
                }).build();
        session = engine.getSession("expired-assembly");
        watchDispatch();
        CompletableFuture<RoundResult> future = engine.submitProgram(session, ProgramRound.of("test", () ->
                Rendered.of(HarnessInput.ofProgram(session, "old program", "test").explicitAgent("old-agent"))));
        ExecutorService executor = daemonExecutor();
        try {
            HarnessInput input = take();
            Future<InputOutcome> old = executor.submit(() -> engine.handle(input));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (AdmissionGate.isAdmitting(session) && System.nanoTime() - deadline < 0) {
                Thread.sleep(5);
            }
            assertFalse(AdmissionGate.isAdmitting(session));
            InputOutcome user = engine.handle(HarnessInput.of(session, "user").explicitAgent("user-agent"));
            try {
                assertEquals(InputOutcome.Kind.TASK, user.getKind());
                release.countDown();
                assertEquals(InputOutcome.Kind.IGNORED, old.get(5, TimeUnit.SECONDS).getKind());
                assertEquals("user-agent", session.attrs().get(HarnessEngine.ATTR_AGENT_EFFECTIVE));
                result(future);
            } finally {
                user.discard();
            }
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void cancelledQueueEntriesDoNotConsumeRetryCapacity() throws Exception {
        engine.shutdown();
        engine = HarnessFixtures.builder(workspace).programMaxQueuedPerSession(1).build();
        session = engine.getSession("retry-capacity");
        watchDispatch();
        CompletableFuture<RoundResult> retry = engine.submitProgram(session, round("retry"));
        HarnessInput first = take();
        InputOutcome user = engine.handle(HarnessInput.of(session, "holds admission"));
        try {
            assertEquals(InputOutcome.Kind.TASK, user.getKind());
            CompletableFuture<RoundResult> queued = engine.submitProgram(session, round("cancelled"));
            assertTrue(queued.cancel(false));
            assertEquals(InputOutcome.Kind.REJECTED, engine.handle(first).getKind());
            assertFalse(retry.isDone(), "取消项不能挤掉退回队首的轮次");
        } finally {
            user.discard();
        }
        accept("retry").discard();
        assertEquals(RoundResult.Reason.CANCELLED, result(retry).getReason());
    }

    @Test
    void blockedTimeoutCallbackDoesNotDelayAnotherSession() throws Exception {
        engine.shutdown();
        engine = HarnessFixtures.builder(workspace).programDispatchTimeoutMs(300)
                .programSweepIntervalMs(10).build();
        session = engine.getSession("slow-return");
        AgentSession other = engine.getSession("other");
        watchDispatch();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<RoundResult> slow = engine.submitProgram(session, ProgramRound.of("test", () ->
                Rendered.of(HarnessInput.ofProgram(session, "slow", "test")).onReturned(() -> {
                    entered.countDown();
                    await(release);
                })).whenBusy(ProgramRound.WhenBusy.DROP));
        try {
            take();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            CompletableFuture<RoundResult> fast = engine.submitProgram(other, ProgramRound.of("test", () ->
                    Rendered.of(HarnessInput.ofProgram(other, "fast", "test"))).whenBusy(ProgramRound.WhenBusy.DROP));
            assertEquals("fast", take().getText());
            assertEquals("dispatch_timeout", fast.get(2, TimeUnit.SECONDS).getDropCause());
        } finally {
            release.countDown();
        }
        assertEquals("dispatch_timeout", result(slow).getDropCause());
    }

    private static ExecutorService daemonExecutor() {
        return Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "program-inbox-test");
            thread.setDaemon(true);
            return thread;
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(8, TimeUnit.SECONDS), "测试未释放回调");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private ProgramRound round(String text) {
        return ProgramRound.of("test", () -> Rendered.of(HarnessInput.ofProgram(session, text, "test")));
    }

    private void watchDispatch() {
        engine.addProgramDispatcher("test-host", null, dispatched::add);
    }

    private HarnessInput take() throws InterruptedException {
        HarnessInput input = dispatched.poll(5, TimeUnit.SECONDS);
        assertNotNull(input, "应收到程序输入");
        return input;
    }

    private InputOutcome accept(String text) throws InterruptedException {
        HarnessInput input = take();
        assertEquals(text, input.getText());
        assertTrue(input.isProgram());
        assertFalse(input.isCommandAware());
        InputOutcome outcome = engine.handle(input);
        assertEquals(InputOutcome.Kind.TASK, outcome.getKind());
        return outcome;
    }

    private static RoundResult result(CompletableFuture<RoundResult> future) throws Exception {
        return future.get(5, TimeUnit.SECONDS);
    }
}
