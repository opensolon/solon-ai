package org.noear.solon.ai.harness;

import features.ai.harness.i18n.HarnessFixtures;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.harness.inbox.ProgramRound;
import org.noear.solon.ai.harness.inbox.Rendered;
import org.noear.solon.ai.harness.inbox.RoundResult;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.InputOutcome;

import java.nio.file.Path;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** 收件箱 offer 与用户轮次归还受理窗口的竞态压测（每次新 JVM）。 */
@Tag("stress")
class ProgramInboxRaceStressTest {
    private static final int ROUNDS = 2_000;

    @TempDir
    Path workspace;

    @Test
    void racingOfferWithUserAdmissionReleaseNeverLosesOrDuplicatesDispatch() throws Exception {
        HarnessEngine engine = HarnessFixtures.engine(workspace);
        AgentSession session = engine.getSession("program-race");
        BlockingQueue<HarnessInput> dispatched = new LinkedBlockingQueue<>();
        AtomicInteger delivered = new AtomicInteger();
        ExecutorService racing = Executors.newFixedThreadPool(2);
        engine.addProgramDispatcher("stress", null, dispatched::add);
        try {
            for (int i = 0; i < ROUNDS; i++) {
                final int n = i;
                InputOutcome user = engine.handle(HarnessInput.of(session, "user-" + n));
                assertEquals(InputOutcome.Kind.TASK, user.getKind());
                CyclicBarrier start = new CyclicBarrier(2);
                CompletableFuture<CompletableFuture<RoundResult>> offered = new CompletableFuture<>();
                CompletableFuture<Void> released = new CompletableFuture<>();
                racing.execute(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                        offered.complete(engine.submitProgram(session, ProgramRound.of("stress", () ->
                                Rendered.of(HarnessInput.ofProgram(session, "program-" + n, "stress")))));
                    } catch (Throwable e) {
                        offered.completeExceptionally(e);
                    }
                });
                racing.execute(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                        user.discard();
                        released.complete(null);
                    } catch (Throwable e) {
                        released.completeExceptionally(e);
                    }
                });
                released.get(5, TimeUnit.SECONDS);
                CompletableFuture<RoundResult> result = offered.get(5, TimeUnit.SECONDS);
                HarnessInput input = dispatched.poll(5, TimeUnit.SECONDS);
                assertNotNull(input, "第 " + n + " 轮没有派发");
                assertEquals("program-" + n, input.getText());
                InputOutcome program = engine.handle(input);
                assertEquals(InputOutcome.Kind.TASK, program.getKind());
                program.discard();
                assertEquals(RoundResult.Reason.CANCELLED, result.get(5, TimeUnit.SECONDS).getReason());
                delivered.incrementAndGet();
            }
            assertEquals(ROUNDS, delivered.get());
            assertEquals(0, dispatched.size(), "不应有重复派发残留");
        } finally {
            racing.shutdownNow();
            engine.shutdown();
        }
    }
}
