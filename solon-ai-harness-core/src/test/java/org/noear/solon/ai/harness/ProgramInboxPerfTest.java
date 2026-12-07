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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §5.3 最小取样。每个方法单独用新 JVM 运行，不在普通测试中采样。
 * 不设耗时预算；P4 内存、旧路径基线及 P6 稳态线程数未测。P5 仅测新路径，完整对照未完成。
 */
@Tag("perf")
@EnabledIfSystemProperty(named = "programInbox.perf", matches = "true")
class ProgramInboxPerfTest {
    private static final int WARMUP_ROUNDS = 3;
    private static final int SAMPLES = 5;
    private static final int DISPATCH_OPS = 1_000;
    private static final int PUMP_OPS = 100_000;
    private static final int PRODUCERS = 8;
    private static final int THROUGHPUT_OPS = 1_000;
    private static final int WAIT_SECONDS = 30; // 有界收敛保护，不是性能门槛
    private static final String CHANNEL = "perf";

    @TempDir
    Path workspace;

    @Test
    void p1IdleDispatch() throws Exception {
        sampleDispatch("P1 submitProgram -> dispatcher", false);
    }

    @Test
    void p2AfterRunDispatch() throws Exception {
        sampleDispatch("P2 afterRun -> dispatcher (core-only, no model run)", true);
    }

    @Test
    void p3EmptyPump() throws Exception {
        HarnessEngine engine = newEngine();
        try {
            AgentSession session = engine.getSession("perf-empty");
            ProgramInbox inbox = engine.programInbox();
            assertFalse(inbox.hasWork());
            sample("P3 empty inbox pump (includes timer overhead)", PUMP_OPS, i -> {
                long start = System.nanoTime();
                inbox.pump(session);
                return System.nanoTime() - start;
            });
            assertFalse(inbox.hasWork());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void p5ConcurrentThroughput() throws Exception {
        HarnessEngine engine = newEngine();
        ExecutorService producers = Executors.newFixedThreadPool(PRODUCERS);
        ExecutorService dispatchers = Executors.newFixedThreadPool(PRODUCERS);
        try {
            AgentSession[] sessions = new AgentSession[PRODUCERS];
            for (int i = 0; i < PRODUCERS; i++) {
                sessions[i] = engine.getSession("perf-throughput-" + i);
            }
            BlockingQueue<HarnessInput> throughputQueue = new LinkedBlockingQueue<>();
            engine.addProgramDispatcher(CHANNEL, null, throughputQueue::add);
            double[] rates = new double[SAMPLES];
            System.out.printf(Locale.ROOT,
                    "P5 concurrent submit -> dispatcher -> handle TASK -> discard -> future terminal | "
                            + "producer threads=%d, dispatcher/handle pool threads=%d, inbox headless dispatch pool=max %d, "
                            + "ops/producer/round=%d, sweep=off, warmup=%d, samples=%d; new path only, "
                            + "old-path baseline unavailable; full P5 comparison incomplete%n",
                    PRODUCERS, PRODUCERS, 64, THROUGHPUT_OPS, WARMUP_ROUNDS, SAMPLES);
            for (int round = 0; round < WARMUP_ROUNDS + SAMPLES; round++) {
                CountDownLatch ready = new CountDownLatch(PRODUCERS * 2);
                CountDownLatch start = new CountDownLatch(1);
                @SuppressWarnings("unchecked")
                CompletableFuture<Void>[] tasks = new CompletableFuture[PRODUCERS * 2];
                for (int worker = 0; worker < PRODUCERS; worker++) {
                    tasks[worker] = CompletableFuture.runAsync(() -> {
                        try {
                            ready.countDown();
                            start.await();
                            for (int op = 0; op < THROUGHPUT_OPS; op++) {
                                HarnessInput input = throughputQueue.poll(WAIT_SECONDS, TimeUnit.SECONDS);
                                if (input == null) {
                                    throw new IllegalStateException("Timed out waiting for P5 dispatch");
                                }
                                InputOutcome outcome = engine.handle(input);
                                if (outcome.getKind() != InputOutcome.Kind.TASK) {
                                    throw new IllegalStateException("Expected TASK, got " + outcome.getKind());
                                }
                                outcome.discard();
                            }
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, dispatchers);
                }
                for (int producer = 0; producer < PRODUCERS; producer++) {
                    final int index = producer;
                    tasks[PRODUCERS + producer] = CompletableFuture.runAsync(() -> {
                        try {
                            ready.countDown();
                            start.await();
                            for (int op = 0; op < THROUGHPUT_OPS; op++) {
                                String text = "p5-" + index + "-" + op;
                                ProgramRound programRound = ProgramRound.of(CHANNEL,
                                        () -> Rendered.of(HarnessInput.ofProgram(sessions[index], text, CHANNEL)));
                                CompletableFuture<RoundResult> future = engine.submitProgram(sessions[index], programRound);
                                RoundResult terminal = future.get(WAIT_SECONDS, TimeUnit.SECONDS);
                                if (terminal.getReason() != RoundResult.Reason.CANCELLED
                                        || !"discarded".equals(terminal.getDropCause())) {
                                    throw new IllegalStateException("Unexpected P5 terminal result: " + terminal);
                                }
                            }
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, producers);
                }
                assertTrue(ready.await(WAIT_SECONDS, TimeUnit.SECONDS), "P5 workers ready timeout");
                long startedAt = System.nanoTime();
                start.countDown();
                for (CompletableFuture<Void> task : tasks) {
                    task.get(WAIT_SECONDS, TimeUnit.SECONDS);
                }
                long elapsed = System.nanoTime() - startedAt;
                assertTrue(throughputQueue.isEmpty(), "存在未认领或多余派发");
                assertFalse(engine.programInbox().hasWork());
                if (round >= WARMUP_ROUNDS) {
                    rates[round - WARMUP_ROUNDS] = (double) PRODUCERS * THROUGHPUT_OPS
                            * TimeUnit.SECONDS.toNanos(1) / elapsed;
                    System.out.printf(Locale.ROOT, "  sample %d: %.1f operations/sec%n",
                            round - WARMUP_ROUNDS + 1, rates[round - WARMUP_ROUNDS]);
                }
            }
            Arrays.sort(rates);
            System.out.printf(Locale.ROOT, "  median across samples: %.1f operations/sec%n", rates[SAMPLES / 2]);
        } finally {
            producers.shutdownNow();
            dispatchers.shutdownNow();
            engine.shutdown();
        }
    }

    private HarnessEngine newEngine() {
        // 只测显式派发路径，不让巡检补派发掩盖丢失或改变计时口径。
        return HarnessFixtures.builder(workspace).programSweepIntervalMs(0).build();
    }

    private void sampleDispatch(String label, boolean afterRun) throws Exception {
        HarnessEngine engine = newEngine();
        try {
            AgentSession session = engine.getSession("perf-dispatch");
            BlockingQueue<Delivery> deliveries = new LinkedBlockingQueue<>();
            engine.addProgramDispatcher(CHANNEL, null, input -> {
                long receivedAt = System.nanoTime();
                deliveries.add(new Delivery(input, receivedAt));
            });
            sample(label, DISPATCH_OPS, i -> {
                String text = "program-" + i;
                ProgramRound round = ProgramRound.of(CHANNEL,
                        () -> Rendered.of(HarnessInput.ofProgram(session, text, CHANNEL)));
                assertTrue(engine.isIdle(session));
                long start;
                CompletableFuture<RoundResult> result;
                if (afterRun) {
                    InputOutcome user = engine.handle(HarnessInput.of(session, "user"));
                    assertEquals(InputOutcome.Kind.TASK, user.getKind());
                    AdmittedRequest request = (AdmittedRequest) user.getRequest();
                    assertTrue(request.hasAdmission());
                    result = engine.submitProgram(session, round);
                    assertTrue(engine.programInbox().hasWork(session));
                    assertFalse(result.isDone());
                    assertTrue(deliveries.isEmpty());
                    // 直接进入真实核心收尾：释放受理占位并 pump。不测模型、运行流注销或宿主耗时。
                    start = System.nanoTime();
                    request.afterRun();
                } else {
                    start = System.nanoTime();
                    result = engine.submitProgram(session, round);
                }
                Delivery delivery = deliveries.poll(WAIT_SECONDS, TimeUnit.SECONDS);
                assertNotNull(delivery, "未收到派发: " + text);
                long elapsed = delivery.receivedAt - start;
                assertTrue(elapsed >= 0, "计时起点前已派发: " + text);
                assertSame(session, delivery.input.getSession());
                assertEquals(text, delivery.input.getText());
                // 在计时之外认领、归还并核对终态；下一次取样从空闲开始。
                InputOutcome program = engine.handle(delivery.input);
                assertEquals(InputOutcome.Kind.TASK, program.getKind());
                program.discard();
                RoundResult terminal = result.get(WAIT_SECONDS, TimeUnit.SECONDS);
                assertEquals(RoundResult.Reason.CANCELLED, terminal.getReason());
                assertEquals("discarded", terminal.getDropCause());
                return elapsed;
            });
            assertTrue(deliveries.isEmpty(), "存在多余派发");
            assertFalse(engine.programInbox().hasWork());
        } finally {
            engine.shutdown();
        }
    }

    private static void sample(String label, int operations, Probe probe) throws Exception {
        System.out.printf(Locale.ROOT,
                "%s | CPU=%s, JVM-visible logical CPUs=%d, OS=%s %s (%s), JDK=%s %s, VM=%s, sweep=off, "
                        + "warmup=%d, samples=%d, ops/round=%d%n",
                label, cpuModel(), Runtime.getRuntime().availableProcessors(), System.getProperty("os.name"),
                System.getProperty("os.version"), System.getProperty("os.arch"), System.getProperty("java.vendor"),
                System.getProperty("java.runtime.version"), System.getProperty("java.vm.name"),
                WARMUP_ROUNDS, SAMPLES, operations);
        long[] times = new long[operations];
        double[] medians = new double[SAMPLES];
        long[] p99s = new long[SAMPLES];
        for (int round = 0; round < WARMUP_ROUNDS + SAMPLES; round++) {
            for (int i = 0; i < operations; i++) {
                times[i] = probe.run(round * operations + i);
            }
            if (round >= WARMUP_ROUNDS) {
                Arrays.sort(times);
                int index = round - WARMUP_ROUNDS;
                medians[index] = (times[(operations - 1) / 2] + times[operations / 2]) / 2.0;
                p99s[index] = times[(int) Math.ceil(operations * 0.99) - 1];
            }
        }
        for (int i = 0; i < SAMPLES; i++) {
            System.out.printf(Locale.ROOT, "  sample %d: median=%.1f ns, p99=%d ns%n", i + 1, medians[i], p99s[i]);
        }
        Arrays.sort(medians);
        Arrays.sort(p99s);
        System.out.printf(Locale.ROOT, "  median across samples: median=%.1f ns, p99=%d ns%n",
                medians[SAMPLES / 2], p99s[SAMPLES / 2]);
    }

    private static String cpuModel() throws InterruptedException {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        try {
            if (os.contains("linux")) {
                try (BufferedReader reader = Files.newBufferedReader(Paths.get("/proc/cpuinfo"))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        int colon = line.indexOf(':');
                        if (colon > 0 && "model name".equals(line.substring(0, colon).trim())) {
                            return line.substring(colon + 1).trim();
                        }
                    }
                }
            } else if (os.contains("mac")) {
                Process process = new ProcessBuilder("sysctl", "-n", "machdep.cpu.brand_string").start();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        process.getInputStream(), StandardCharsets.UTF_8))) {
                    if (process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() == 0) {
                        String model = reader.readLine();
                        if (model != null && !model.trim().isEmpty()) {
                            return model.trim();
                        }
                    }
                } finally {
                    process.destroyForcibly();
                }
            }
        } catch (IOException | SecurityException ignored) {
            // 环境元数据取不到时，请在报告里手工补录，不影响取样。
        }
        String model = System.getenv("PROCESSOR_IDENTIFIER");
        return model == null || model.trim().isEmpty() ? "unknown (record manually)" : model;
    }

    @FunctionalInterface
    private interface Probe {
        long run(int iteration) throws Exception;
    }

    private static final class Delivery {
        final HarnessInput input;
        final long receivedAt;

        Delivery(HarnessInput input, long receivedAt) {
            this.input = input;
            this.receivedAt = receivedAt;
        }
    }
}
