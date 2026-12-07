/*
 * Copyright 2017-2026 noear.org and authors
 * Licensed under the Apache License, Version 2.0 (https://www.apache.org/licenses/LICENSE-2.0).
 */
package org.noear.solon.ai.harness;

import features.ai.harness.i18n.HarnessFixtures;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.harness.inbox.ProgramRound;
import org.noear.solon.ai.harness.inbox.Rendered;
import org.noear.solon.ai.harness.inbox.RoundResult;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.InputOutcome;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §5.3 P6 长期 / 多引擎成本：多个引擎使用缺省巡检周期（2 s）与缺省派发超时（30 s），持续混合负载
 * （正常受理、宿主收到却不 handle 的超时、忙时 DROP），按固定间隔采样 ProgramInbox 线程数与 CPU，
 * 负载停止后确认线程回收、全部 future 收口。
 *
 * <p>时长用 {@code -DprogramInbox.longRunSeconds=N}（缺省 300）。只测引擎侧，不含模型与宿主执行。</p>
 */
@Tag("perf")
@EnabledIfSystemProperty(named = "programInbox.perf", matches = "true")
class ProgramInboxLongRunPerfTest {
    private static final String CHANNEL = "p6-long-run";
    private static final int ENGINES = 4;
    private static final int SESSIONS_PER_ENGINE = 50;
    private static final long OFFER_INTERVAL_MS = 20;
    private static final long SAMPLE_INTERVAL_MS = 5_000;
    /** 宿主「收到却不 handle」的比例：走 30 s 派发超时与巡检退回路径 */
    private static final double IGNORE_RATIO = 0.02;
    private static final int PER_ENGINE_THREAD_CAP = 64;

    @TempDir
    Path workspace;

    @Test
    void p6LongRunMultiEngineCost() throws Exception {
        long seconds = Long.getLong("programInbox.longRunSeconds", 300L);
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        Map<String, Integer> baselineThreads = programThreads(mx);
        long baselineCpu = programCpuNanos(mx);
        List<HarnessEngine> engines = new ArrayList<>();
        ExecutorService hosts = Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "p6-host");
            t.setDaemon(true);
            return t;
        });
        ConcurrentLinkedQueue<CompletableFuture<RoundResult>> futures = new ConcurrentLinkedQueue<>();
        Random random = new Random(42);
        AtomicLong ignored = new AtomicLong();
        AtomicLong handled = new AtomicLong();
        List<int[]> samples = new ArrayList<>();
        try {
            for (int e = 0; e < ENGINES; e++) {
                HarnessEngine engine = HarnessFixtures.builder(Files.createDirectory(workspace.resolve("p6-long-" + e))).build();
                engines.add(engine);
                engine.addProgramDispatcher(CHANNEL, null, input -> {
                    if (input.getText().startsWith("ignore")) {
                        ignored.incrementAndGet(); // 宿主收到却一直不 handle：等派发超时由巡检退回
                        return;
                    }
                    hosts.execute(() -> {
                        InputOutcome outcome = engine.handle(input);
                        if (outcome.getKind() == InputOutcome.Kind.TASK) {
                            outcome.discard();
                        }
                        handled.incrementAndGet();
                    });
                });
            }
            System.out.printf(Locale.ROOT, "P6 long run | engines=%d, sessions/engine=%d, offer every %d ms, ignore=%.0f%%, "
                            + "duration=%d s, default sweep=2000 ms, default dispatch timeout=30000 ms; CPUs=%d, JDK=%s%n",
                    ENGINES, SESSIONS_PER_ENGINE, OFFER_INTERVAL_MS, IGNORE_RATIO * 100, seconds,
                    Runtime.getRuntime().availableProcessors(), System.getProperty("java.runtime.version"));
            System.out.println("  baseline program threads=" + baselineThreads);

            long start = System.nanoTime();
            long end = start + TimeUnit.SECONDS.toNanos(seconds);
            long nextSample = System.currentTimeMillis() + SAMPLE_INTERVAL_MS;
            long offers = 0;
            int peakSweepSession = 0;
            int peakDispatch = 0;
            while (System.nanoTime() < end) {
                HarnessEngine engine = engines.get(random.nextInt(ENGINES));
                AgentSession session = engine.getSession("p6-long-s" + random.nextInt(SESSIONS_PER_ENGINE));
                String text = (random.nextDouble() < IGNORE_RATIO ? "ignore-" : "run-") + offers;
                ProgramRound.WhenBusy busy = random.nextBoolean() ? ProgramRound.WhenBusy.REQUEUE : ProgramRound.WhenBusy.DROP;
                futures.add(engine.submitProgram(session, ProgramRound.of(CHANNEL,
                        () -> Rendered.of(HarnessInput.ofProgram(session, text, CHANNEL))).whenBusy(busy)));
                offers++;
                if (System.currentTimeMillis() >= nextSample) {
                    Map<String, Integer> now = programThreads(mx);
                    int sweepSession = now.getOrDefault("program-sweep-session", 0);
                    int dispatch = now.getOrDefault("program-dispatch", 0);
                    peakSweepSession = Math.max(peakSweepSession, sweepSession);
                    peakDispatch = Math.max(peakDispatch, dispatch);
                    samples.add(new int[]{(int) TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start),
                            now.getOrDefault("program-sweep", 0), sweepSession, dispatch, mx.getThreadCount()});
                    nextSample += SAMPLE_INTERVAL_MS;
                }
                Thread.sleep(OFFER_INTERVAL_MS);
            }
            long loadNanos = System.nanoTime() - start;
            long loadCpu = programCpuNanos(mx) - baselineCpu;

            // 停止负载：等最后一批派发超时（每次 30 s，最多重派几次）与线程空闲回收（30 s）
            long settleDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180);
            boolean allDone = false;
            while (System.nanoTime() < settleDeadline) {
                allDone = futures.stream().allMatch(CompletableFuture::isDone);
                Map<String, Integer> now = programThreads(mx);
                if (allDone && now.getOrDefault("program-sweep-session", 0) == 0 && now.getOrDefault("program-dispatch", 0) == 0) {
                    break;
                }
                Thread.sleep(1_000);
            }
            Map<String, Integer> settled = programThreads(mx);
            Map<RoundResult.Reason, Integer> reasons = new EnumMap<>(RoundResult.Reason.class);
            Map<String, Integer> causes = new HashMap<>();
            for (CompletableFuture<RoundResult> f : futures) {
                RoundResult r = f.getNow(null);
                if (r != null) {
                    reasons.merge(r.getReason(), 1, Integer::sum);
                    if (r.getDropCause() != null) {
                        causes.merge(r.getDropCause(), 1, Integer::sum);
                    }
                }
            }

            System.out.println("  t(s)  program-sweep  sweep-session  dispatch  jvm-threads");
            for (int[] s : samples) {
                System.out.printf(Locale.ROOT, "  %4d  %13d  %13d  %8d  %11d%n", s[0], s[1], s[2], s[3], s[4]);
            }
            System.out.printf(Locale.ROOT, "  offers=%d, handled=%d, ignored(timeout path)=%d, reasons=%s, causes=%s%n",
                    offers, handled.get(), ignored.get(), reasons, causes);
            System.out.printf(Locale.ROOT, "  peak sweep-session=%d (cap %d), peak dispatch=%d (cap %d)%n",
                    peakSweepSession, ENGINES * PER_ENGINE_THREAD_CAP, peakDispatch, ENGINES * PER_ENGINE_THREAD_CAP);
            System.out.printf(Locale.ROOT, "  program-* thread CPU during load=%.1f ms over %.1f s => %.3f%% of one core%n",
                    loadCpu / 1e6, loadNanos / 1e9, 100.0 * loadCpu / loadNanos);
            System.out.println("  after settle program threads=" + settled + ", all futures done=" + allDone);

            assertTrue(allDone, "负载停止后全部 future 应收口");
            // 允许残留至多 1-2 个刚跑完、还没满 30 秒空闲期的 worker（无等待队列，不会再接新活）
            assertTrue(settled.getOrDefault("program-sweep-session", 0) <= 2,
                    "巡检工作线程应基本回收到 0：" + settled);
            assertTrue(settled.getOrDefault("program-dispatch", 0) <= 2,
                    "无头派发线程应基本回收到 0：" + settled);
            assertEquals(ENGINES, settled.getOrDefault("program-sweep", 0) - baselineThreads.getOrDefault("program-sweep", 0),
                    "每引擎常驻一个巡检定时线程");
            assertTrue(peakSweepSession <= ENGINES * PER_ENGINE_THREAD_CAP);
        } finally {
            engines.forEach(HarnessEngine::shutdown);
            hosts.shutdownNow();
            Thread.sleep(2_000);
            // 引擎关闭后不得留下巡检/派发线程（真正的泄漏判据）
            Map<String, Integer> afterClose = programThreads(mx);
            System.out.println("  after engine shutdown program threads=" + afterClose);
            assertEquals(0, afterClose.getOrDefault("program-sweep-session", 0), "引擎关闭后巡检工作线程必须全部退出");
            assertEquals(0, afterClose.getOrDefault("program-sweep", 0), "引擎关闭后巡检定时线程必须全部退出");
            assertEquals(0, afterClose.getOrDefault("program-dispatch", 0), "引擎关闭后派发线程必须全部退出");
        }
    }

    private static Map<String, Integer> programThreads(ThreadMXBean mx) {
        Map<String, Integer> counts = new HashMap<>();
        for (ThreadInfo info : mx.getThreadInfo(mx.getAllThreadIds())) {
            if (info != null && info.getThreadName().startsWith("program-")) {
                counts.merge(info.getThreadName(), 1, Integer::sum);
            }
        }
        return counts;
    }

    private static long programCpuNanos(ThreadMXBean mx) {
        long total = 0;
        for (long id : mx.getAllThreadIds()) {
            ThreadInfo info = mx.getThreadInfo(id);
            if (info != null && info.getThreadName().startsWith("program-")) {
                long cpu = mx.getThreadCpuTime(id);
                if (cpu > 0) {
                    total += cpu;
                }
            }
        }
        return total;
    }
}
