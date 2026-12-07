package org.noear.solon.ai.harness;

import features.ai.harness.i18n.HarnessFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.harness.inbox.ProgramRound;
import org.noear.solon.ai.harness.inbox.Rendered;
import org.noear.solon.ai.harness.inbox.RoundResult;
import org.noear.solon.ai.harness.input.HarnessInput;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProgramInboxShutdownIsolationTest {
    @TempDir
    Path workspace;

    @Test
    void blockedReturnCallbackDoesNotBlockOtherSessionShutdownFuture() throws Exception {
        HarnessEngine engine = HarnessFixtures.builder(workspace).programSweepIntervalMs(0).build();
        CountDownLatch firstCallbackEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstCallback = new CountDownLatch(1);
        LinkedBlockingQueue<HarnessInput> dispatched = new LinkedBlockingQueue<>();
        try {
            engine.addProgramDispatcher("shutdown-test", null, dispatched::add);
            AgentSession blocked = engine.getSession("shutdown-blocked");
            CompletableFuture<RoundResult> first = engine.submitProgram(blocked, ProgramRound.of("shutdown", () ->
                    Rendered.of(HarnessInput.ofProgram(blocked, "blocked", "shutdown")).onReturned(() -> {
                        firstCallbackEntered.countDown();
                        await(releaseFirstCallback);
                    })));
            assertTrue(dispatched.poll(5, TimeUnit.SECONDS) != null);

            // 超过巡检池的 64 个线程加 256 个队列位；关闭不能通过拒绝任务而漏掉会话。
            List<CompletableFuture<RoundResult>> others = new ArrayList<>();
            for (int i = 0; i < 352; i++) {
                AgentSession other = engine.getSession("shutdown-other-" + i);
                others.add(engine.submitProgram(other, ProgramRound.of("shutdown", () ->
                        Rendered.of(HarnessInput.ofProgram(other, "other", "shutdown")))));
                assertTrue(dispatched.poll(5, TimeUnit.SECONDS) != null);
            }
            assertTrue(!first.isDone() && others.stream().noneMatch(CompletableFuture::isDone));
            engine.shutdown();

            assertTrue(firstCallbackEntered.await(5, TimeUnit.SECONDS), "首会话返回回调应进入阻塞闸门");
            CompletableFuture.allOf(others.toArray(new CompletableFuture<?>[0])).get(5, TimeUnit.SECONDS);
            for (CompletableFuture<RoundResult> other : others) {
                assertEquals(RoundResult.Reason.CANCELLED, other.join().getReason());
            }
            releaseFirstCallback.countDown();
            assertEquals(RoundResult.Reason.CANCELLED, first.get(5, TimeUnit.SECONDS).getReason());
        } finally {
            releaseFirstCallback.countDown();
            engine.shutdown();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "测试未释放阻塞回调");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
