package org.noear.solon.ai.harness;

import features.ai.harness.i18n.HarnessFixtures;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.harness.inbox.ProgramRound;
import org.noear.solon.ai.harness.inbox.Rendered;
import org.noear.solon.ai.harness.inbox.RoundResult;
import org.noear.solon.ai.harness.input.HarnessInput;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("stress")
class ProgramInboxSweepThreadTest {
    private static final String CHANNEL = "sweep-thread-test";
    private static final int OBSERVATION_SECONDS = 7;
    private static final int SETTLE_SECONDS = 10;
    private static final int MAX_SWEEP_THREADS = 64;

    @TempDir
    Path workspace;

    @Test
    void observesSweepThreadsWhileTimedOutSessionsReturnConcurrently() throws Exception {
        for (int sessionCount : new int[]{8, 32, 128}) {
            observe(sessionCount);
        }
    }

    @Test
    @Tag("perf")
    @EnabledIfSystemProperty(named = "programInbox.perf", matches = "true")
    void p6DefaultSweepCadenceDoesNotCreateWorkersPerRepeatedScan() throws Exception {
        final int enginesCount = 2;
        final int sessionsPerEngine = 4;
        List<HarnessEngine> engines = new ArrayList<>();
        List<ThreadPoolExecutor> pools = new ArrayList<>();
        List<CompletableFuture<RoundResult>> futures = new ArrayList<>();
        CountDownLatch entered = new CountDownLatch(enginesCount * sessionsPerEngine);
        CountDownLatch release = new CountDownLatch(1);
        try {
            for (int i = 0; i < enginesCount; i++) {
                HarnessEngine engine = HarnessFixtures.builder(Files.createDirectory(workspace.resolve("p6-default-" + i)))
                        .programDispatchTimeoutMs(2200).build(); // 使用默认 2,000 ms sweep interval
                engines.add(engine);
                pools.add((ThreadPoolExecutor) HarnessFixtures.get(engine.programInbox(), "sweepWorkers"));
                engine.addProgramDispatcher(CHANNEL, null, input -> { });
                for (int j = 0; j < sessionsPerEngine; j++) {
                    AgentSession session = engine.getSession("p6-default-session-" + j);
                    Rendered rendered = Rendered.of(HarnessInput.ofProgram(session, "expire", CHANNEL)).onReturned(() -> {
                        entered.countDown();
                        try {
                            release.await(60, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
                    futures.add(engine.submitProgram(session,
                            ProgramRound.of(CHANNEL, () -> rendered).whenBusy(ProgramRound.WhenBusy.DROP)));
                }
            }
            assertTrue(entered.await(30, TimeUnit.SECONDS), "默认巡检周期内应出现超时回调");
            for (int i = 0; i < enginesCount; i++) {
                int size = pools.get(i).getPoolSize();
                assertTrue(size <= MAX_SWEEP_THREADS, "默认巡检仍受每引擎硬上限保护: " + size);
                System.out.printf("P6 默认巡检：engine=%d sessions=%d poolSize=%d active=%d，enteredCallbacks=%d%n",
                        i, sessionsPerEngine, size, pools.get(i).getActiveCount(), enginesCount * sessionsPerEngine - entered.getCount());
            }
            release.countDown();
            CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0])).get(30, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            engines.forEach(HarnessEngine::shutdown);
        }
    }

    @Test
    @Tag("perf")
    @EnabledIfSystemProperty(named = "programInbox.perf", matches = "true")
    void p6ReclaimsSweepWorkersAfterOverlappingEngineLoad() throws Exception {
        final int engineCount = 2;
        final int sessionsPerEngine = 4;
        final int waitSeconds = 30; // 仅防止等待挂起，不作为运行速度指标。
        final int idleSeconds = 30;
        final int reclaimGraceSeconds = 15;
        List<HarnessEngine> engines = new ArrayList<>();
        List<ThreadPoolExecutor> pools = new ArrayList<>();
        List<ScheduledExecutorService> timers = new ArrayList<>();
        List<CompletableFuture<RoundResult>> futures = new ArrayList<>();
        CountDownLatch entered = new CountDownLatch(engineCount * sessionsPerEngine);
        CountDownLatch release = new CountDownLatch(1);
        try {
            for (int i = 0; i < engineCount; i++) {
                HarnessEngine engine = HarnessFixtures.builder(Files.createDirectory(workspace.resolve("p6-" + i)))
                        .programDispatchTimeoutMs(5000).programSweepIntervalMs(5)
                        .build();
                engines.add(engine);
                // 只读本引擎拥有的执行器，不用 JVM 全局线程名计数。
                pools.add((ThreadPoolExecutor) HarnessFixtures.get(engine.programInbox(), "sweepWorkers"));
                timers.add((ScheduledExecutorService) HarnessFixtures.get(engine.programInbox(), "sweeper"));
                engine.addProgramDispatcher(CHANNEL, null, input -> { });
            }
            assertNotSame(pools.get(0), pools.get(1));
            assertNotSame(timers.get(0), timers.get(1));

            for (HarnessEngine engine : engines) {
                for (int i = 0; i < sessionsPerEngine; i++) {
                    AgentSession session = engine.getSession("p6-sweep-" + i);
                    Rendered rendered = Rendered.of(HarnessInput.ofProgram(session, "expire", CHANNEL))
                            .onReturned(() -> {
                                entered.countDown();
                                try {
                                    release.await(2L * waitSeconds, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            });
                    futures.add(engine.submitProgram(session,
                            ProgramRound.of(CHANNEL, () -> rendered).whenBusy(ProgramRound.WhenBusy.DROP)));
                }
            }

            // 所有超时回调同时停在闸门前，确定性地观察两个引擎的重叠负载。
            assertTrue(entered.await(waitSeconds, TimeUnit.SECONDS), "两个引擎的超时回调都应进入闸门");
            for (CompletableFuture<RoundResult> future : futures) {
                assertFalse(future.isDone(), "释放回调前任务不应结束");
            }
            int totalWorkers = 0;
            for (int i = 0; i < engineCount; i++) {
                ThreadPoolExecutor pool = pools.get(i);
                int active = pool.getActiveCount();
                int size = pool.getPoolSize();
                int largest = pool.getLargestPoolSize();
                totalWorkers += size;
                assertTrue(active >= sessionsPerEngine, "引擎 " + i + " 应有多个巡检工作线程同时处理超时");
                assertTrue(largest <= MAX_SWEEP_THREADS, "引擎 " + i + " 巡检池不应突破线程上限");
                assertTrue(pool.getCorePoolSize() == 0 || pool.allowsCoreThreadTimeOut(), "巡检线程必须可闲置回收");
                assertEquals(TimeUnit.SECONDS.toNanos(idleSeconds), pool.getKeepAliveTime(TimeUnit.NANOSECONDS));
                System.out.printf("P6 重叠负载：engine=%d，active=%d，poolSize=%d，largest=%d%n",
                        i, active, size, largest);
            }
            System.out.printf("P6 重叠负载合计：engines=%d，sweep workers=%d%n", engineCount, totalWorkers);

            release.countDown();
            CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0])).get(waitSeconds, TimeUnit.SECONDS);
            long idleStart = System.nanoTime();
            for (CompletableFuture<RoundResult> future : futures) {
                RoundResult result = future.join(); // allOf 已确认全部完成。
                assertEquals(RoundResult.Reason.FAILED, result.getReason());
                assertEquals("dispatch_timeout", result.getDropCause());
            }
            for (HarnessEngine engine : engines) {
                assertFalse(engine.programInbox().hasWork(), "最后一批任务完成后收件箱应为空");
            }

            // future 先于巡检 worker 返回；等待完整闲置窗口，并给最终退出留调度余量。
            TimeUnit.SECONDS.sleep(idleSeconds);
            long reclaimDeadline = idleStart + TimeUnit.SECONDS.toNanos(idleSeconds + reclaimGraceSeconds);
            while (pools.stream().anyMatch(pool -> pool.getPoolSize() != 0) && System.nanoTime() < reclaimDeadline) {
                TimeUnit.MILLISECONDS.sleep(100);
            }
            for (int i = 0; i < engineCount; i++) {
                assertEquals(0, pools.get(i).getPoolSize(), "引擎 " + i + " 的巡检 worker 应在闲置后全部退出");
                assertFalse(pools.get(i).isShutdown(), "必须在引擎关闭前验证闲置回收");
                assertFalse(timers.get(i).isShutdown(), "定时池应保留到引擎关闭");
            }
            System.out.printf("P6 闲置回收：engines=%d，workers=0，观察窗口=%d ms%n", engineCount,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - idleStart));

            for (int i = 0; i < engineCount; i++) {
                engines.get(i).shutdown();
                assertTrue(timers.get(i).awaitTermination(waitSeconds, TimeUnit.SECONDS),
                        "引擎 " + i + " 关闭后巡检定时线程应退出");
                assertTrue(pools.get(i).awaitTermination(waitSeconds, TimeUnit.SECONDS),
                        "引擎 " + i + " 关闭后巡检池应终止");
            }
        } finally {
            release.countDown();
            engines.forEach(HarnessEngine::shutdown);
        }
    }

    @RepeatedTest(5)
    @Tag("stress")
    void saturatedSweepQueueRetriesRemainingSessions() throws Exception {
        final int sessionCount = 352;
        HarnessEngine engine = HarnessFixtures.builder(Files.createDirectory(workspace.resolve("sweep-saturation")))
                .programDispatchTimeoutMs(1000).programSweepIntervalMs(10).build();
        CountDownLatch entered = new CountDownLatch(MAX_SWEEP_THREADS);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger returned = new AtomicInteger();
        java.util.concurrent.ConcurrentHashMap<String, Long> callbackStartedAt = new java.util.concurrent.ConcurrentHashMap<>();
        List<String> sessionIds = new ArrayList<>(sessionCount);
        List<CompletableFuture<RoundResult>> futures = new ArrayList<>(sessionCount);
        ThreadPoolExecutor pool = (ThreadPoolExecutor) HarnessFixtures.get(engine.programInbox(), "sweepWorkers");
        try {
            engine.addProgramDispatcher(CHANNEL, null, input -> { });
            for (int i = 0; i < sessionCount; i++) {
                AgentSession session = engine.getSession("sweep-saturated-" + i);
                sessionIds.add(session.getSessionId());
                Rendered rendered = Rendered.of(HarnessInput.ofProgram(session, "expire", CHANNEL))
                        .onReturned(() -> {
                            returned.incrementAndGet();
                            if (Thread.currentThread().getName().equals("program-sweep-session")) {
                                callbackStartedAt.putIfAbsent(session.getSessionId(), System.nanoTime());
                                entered.countDown();
                                try {
                                    release.await(2L * SETTLE_SECONDS, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                        });
                futures.add(engine.submitProgram(session, ProgramRound.of(CHANNEL, () -> rendered)
                        .whenBusy(ProgramRound.WhenBusy.DROP)));
            }
            assertTrue(entered.await(OBSERVATION_SECONDS, TimeUnit.SECONDS), "64个 worker 均应占用");
            long saturatedAt = System.nanoTime();
            // 饱和的会话本轮被拒（池满），由后续巡检周期重试；不钻探队列实现细节
            assertEquals(MAX_SWEEP_THREADS, pool.getActiveCount());
            assertEquals(0, pool.getQueue().size(), "巡检不使用等待队列：没空闲线程就拒绝本次扫描，下个周期重试");
            assertTrue(futures.stream().noneMatch(CompletableFuture::isDone),
                    "被回调闸门阻塞期间条目仍在处理中，不能提前误报终态");
            release.countDown();
            CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]))
                    .get(OBSERVATION_SECONDS * 10L, TimeUnit.SECONDS);
            assertEquals(sessionCount, returned.get(), "每个超时项目都应最终结算一次");
            long latestCallback = callbackStartedAt.values().stream().mapToLong(Long::longValue).max().orElse(saturatedAt);
            long queueRetryMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, latestCallback - saturatedAt));
            System.out.printf("P6 饱和扫描：sessions=%d，threadLimit=%d，排队=无（直接拒绝、下周期重试），最后一会话回调相对饱和点=%d ms%n",
                    sessionCount, MAX_SWEEP_THREADS, queueRetryMs);
            assertEquals(sessionCount, callbackStartedAt.size(), "所有会话最终都必须实际进入收尾回调");
            assertTrue(queueRetryMs < TimeUnit.SECONDS.toMillis(SETTLE_SECONDS * 8L),
                    "所有扫描应在有界等待内获得重试机会：" + queueRetryMs + "ms");
            assertEquals(0, pool.getActiveCount());
            assertTrue(pool.getLargestPoolSize() <= MAX_SWEEP_THREADS);
            for (CompletableFuture<RoundResult> future : futures) {
                assertEquals(RoundResult.Reason.FAILED, future.join().getReason());
                assertEquals("dispatch_timeout", future.join().getDropCause());
            }
        } finally {
            release.countDown();
            engine.shutdown();
        }
    }

    private static boolean awaitCondition(java.util.function.BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(10);
        }
        return condition.getAsBoolean();
    }

    private void observe(int sessionCount) throws Exception {
        // 每档使用新引擎，不复用上一档缓存的巡检线程。
        HarnessEngine engine = HarnessFixtures.builder(workspace)
                .programDispatchTimeoutMs(5000).programSweepIntervalMs(5)
                .build();
        CountDownLatch entered = new CountDownLatch(Math.min(sessionCount, MAX_SWEEP_THREADS));
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger activeSweepThreads = new AtomicInteger();
        AtomicInteger peakSweepThreads = new AtomicInteger();
        List<AgentSession> sessions = new ArrayList<>();
        List<ProgramRound> rounds = new ArrayList<>();
        List<AtomicInteger> returns = new ArrayList<>();
        List<CompletableFuture<RoundResult>> futures = new ArrayList<>();
        try {
            // 模拟宿主收到派发但不调用 handle，让票据自然超时。
            engine.addProgramDispatcher(CHANNEL, null, input -> { });
            for (int i = 0; i < sessionCount; i++) {
                AgentSession session = engine.getSession("sweep-" + i);
                AtomicInteger returned = new AtomicInteger();
                Rendered rendered = Rendered.of(HarnessInput.ofProgram(session, "expire", CHANNEL))
                        .onReturned(() -> {
                            returned.incrementAndGet();
                            if (!"program-sweep-session".equals(Thread.currentThread().getName())) {
                                return;
                            }
                            int active = activeSweepThreads.incrementAndGet();
                            peakSweepThreads.accumulateAndGet(active, Math::max);
                            entered.countDown();
                            try {
                                release.await(SETTLE_SECONDS, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } finally {
                                activeSweepThreads.decrementAndGet();
                            }
                        });
                sessions.add(session);
                returns.add(returned);
                // DROP 禁止超时重派，使一个会话只贡献一个待收尾的回调。
                rounds.add(ProgramRound.of(CHANNEL, () -> rendered).whenBusy(ProgramRound.WhenBusy.DROP));
            }
            for (int i = 0; i < sessionCount; i++) {
                futures.add(engine.submitProgram(sessions.get(i), rounds.get(i)));
            }

            // 验证巡检回调与会话数解耦：超过池容量的会话须在释放已进入的回调后继续收口。
            assertTrue(entered.await(OBSERVATION_SECONDS, TimeUnit.SECONDS), "有限线程池应启动首批回调");
            assertEquals(Math.min(sessionCount, MAX_SWEEP_THREADS), peakSweepThreads.get(),
                    "受控阻塞场景应启动至巡检池固定线程上限");
            System.out.printf("P6 受控超时并发：sessions=%d，sweep worker 上限=%d，观测峰值=%d（非稳态总线程数）%n",
                    sessionCount, MAX_SWEEP_THREADS, peakSweepThreads.get());
            release.countDown();

            CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]))
                    .get(SETTLE_SECONDS, TimeUnit.SECONDS);
            for (int i = 0; i < sessionCount; i++) {
                assertEquals(1, returns.get(i).get(), sessions.get(i).getSessionId() + " 应恰好归还一次；result="
                        + futures.get(i).get(1, TimeUnit.SECONDS).getReason() + "/"
                        + futures.get(i).get(1, TimeUnit.SECONDS).getDropCause());
            }
        } finally {
            release.countDown();
            engine.shutdown();
        }
    }
}
