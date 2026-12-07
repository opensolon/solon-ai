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
import org.noear.solon.ai.harness.inbox.RoundResult;

import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §5.3 P4：同 JVM 配对测量，记录 HotSpot 活对象直方图及整堆波动；不把浅层对象大小当作 retained size。
 * 单独运行本类，建议用新开 HotSpot fork（{@code -DforkCount=1 -DreuseForks=false}），
 * 测试 JVM 固定为 {@code -Xms256m -Xmx256m -XX:+UseSerialGC -XX:-DisableExplicitGC}。
 * 重跑时保持 JDK、GC、堆参数一致；在测评报告中另记 CPU 型号。
 */
@Tag("perf")
@EnabledIfSystemProperty(named = "programInbox.perf", matches = "true")
class ProgramInboxMemoryPerfTest {
    private static final int WARMUP_ROUNDS = 3;
    private static final int SAMPLES = 5;
    private static final int SESSIONS = 400;
    private static final int ENTRIES_PER_SESSION = 25;
    private static final int BASE_ENTRIES_PER_SESSION = 5;
    private static final int ENTRIES = SESSIONS * (BASE_ENTRIES_PER_SESSION + ENTRIES_PER_SESSION);
    private static final int DELTA_ENTRIES = SESSIONS * ENTRIES_PER_SESSION;
    private static final long HOLD_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(10);

    @TempDir
    Path workspace;

    /** 真实投递里每条的提示词 / 合并键规模（goal 提示、任务通知键）：用 256 字符估算。 */
    private static final int PAYLOAD_CHARS = 256;

    /**
     * P4 完整留存：全量 GC 后活对象直方图 Total 的差值。它只统计存活对象，包含队列扩容、每条捕获的
     * renderer 与提示词，不受空闲堆碎片影响；预分配的校验引用数组在基线前分配，不计入。
     */
    @Test
    void p4RetainedPerQueuedEntry() throws Exception {
        for (boolean payload : new boolean[]{false, true}) {
            System.out.printf(Locale.ROOT, "P4 retained (live-object histogram Total delta) | variant=%s, sessions=%d, "
                            + "entries/session=%d->%d, warmup=%d, samples=%d%n",
                    payload ? "per-item renderer + " + PAYLOAD_CHARS + "-char prompt" : "shared renderer, no payload",
                    SESSIONS, BASE_ENTRIES_PER_SESSION, BASE_ENTRIES_PER_SESSION + ENTRIES_PER_SESSION, WARMUP_ROUNDS, SAMPLES);
            for (int i = 0; i < WARMUP_ROUNDS; i++) {
                samplePair(payload);
            }
            long[] totals = new long[SAMPLES];
            long[] attributed = new long[SAMPLES];
            Snapshot[] medianPair = null;
            List<Snapshot[]> pairs = new ArrayList<>();
            for (int i = 0; i < SAMPLES; i++) {
                Snapshot[] pair = samplePair(payload);
                pairs.add(pair);
                totals[i] = pair[1].total - pair[0].total;
                attributed[i] = attributedDelta(pair);
                System.out.printf(Locale.ROOT, "  sample %d: live-total delta=%d B; positive per-class sum=%d B (%.1f B/entry)%n",
                        i + 1, totals[i], attributed[i], (double) attributed[i] / DELTA_ENTRIES);
            }
            long[] sorted = totals.clone();
            Arrays.sort(sorted);
            long median = sorted[SAMPLES / 2];
            for (int i = 0; i < SAMPLES; i++) {
                if (totals[i] == median) {
                    medianPair = pairs.get(i);
                    break;
                }
            }
            long[] sortedAttributed = attributed.clone();
            Arrays.sort(sortedAttributed);
            long medianAttributed = sortedAttributed[SAMPLES / 2];
            System.out.printf(Locale.ROOT, "  median: live-total delta=%d B（可为负，JVM 内部对象会收缩，不作预算依据）; "
                            + "positive per-class sum=%d B => %.1f B/entry (budget 2048 B)%n",
                    median, medianAttributed, (double) medianAttributed / DELTA_ENTRIES);
            printTopClassDeltas(medianPair);
            assertTrue((double) medianAttributed / DELTA_ENTRIES <= 2048, "P4 每条留存超出 2 KB 预算");
        }
    }

    /** 所有“增加量”的保守上界（不扣除 JVM 内部类的收缩），作为每条留存的预算依据。 */
    private static long attributedDelta(Snapshot[] pair) {
        long sum = 0;
        for (Map.Entry<String, Long> e : pair[1].classBytes.entrySet()) {
            long d = e.getValue() - pair[0].classBytes.getOrDefault(e.getKey(), 0L);
            if (d > 0) {
                sum += d;
            }
        }
        return sum;
    }

    private static void printTopClassDeltas(Snapshot[] pair) {
        List<Map.Entry<String, Long>> deltas = new ArrayList<>();
        for (Map.Entry<String, Long> e : pair[1].classBytes.entrySet()) {
            long d = e.getValue() - pair[0].classBytes.getOrDefault(e.getKey(), 0L);
            if (d > 0) {
                deltas.add(new java.util.AbstractMap.SimpleEntry<>(e.getKey(), d));
            }
        }
        deltas.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        for (int i = 0; i < Math.min(8, deltas.size()); i++) {
            System.out.printf(Locale.ROOT, "    %-70s +%d B (%.1f B/entry)%n", deltas.get(i).getKey(), deltas.get(i).getValue(),
                    (double) deltas.get(i).getValue() / DELTA_ENTRIES);
        }
    }

    @Test
    void p4QueuedHeapDelta() throws Exception {
        System.out.printf(Locale.ROOT,
                "P4 approximate used-heap delta after explicit GC (not exact retained size) | "
                        + "sessions=%d, entries/session=%d->%d, sweep=off, warmup=%d, samples=%d; shared renderer, no payload%n",
                SESSIONS, BASE_ENTRIES_PER_SESSION, BASE_ENTRIES_PER_SESSION + ENTRIES_PER_SESSION, WARMUP_ROUNDS, SAMPLES);
        System.out.printf(Locale.ROOT, "  OS=%s %s (%s), JVM-visible logical CPUs=%d, JDK=%s %s, VM=%s, "
                        + "GC=%s, max heap=%d B, JVM args=%s%n",
                System.getProperty("os.name"), System.getProperty("os.version"), System.getProperty("os.arch"),
                Runtime.getRuntime().availableProcessors(), System.getProperty("java.vendor"),
                System.getProperty("java.runtime.version"), System.getProperty("java.vm.name"),
                ManagementFactory.getGarbageCollectorMXBeans().stream().map(gc -> gc.getName()).collect(Collectors.joining(", ")),
                Runtime.getRuntime().maxMemory(), ManagementFactory.getRuntimeMXBean().getInputArguments());
        for (int i = 0; i < WARMUP_ROUNDS; i++) {
            samplePair(false);
        }
        long[] heapDeltas = new long[SAMPLES];
        long[] trackedDeltas = new long[SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            Snapshot[] pair = samplePair(false);
            heapDeltas[i] = pair[1].heap - pair[0].heap;
            trackedDeltas[i] = pair[1].trackedBytes - pair[0].trackedBytes;
            System.out.printf(Locale.ROOT, "  sample %d: whole heap delta=%d B; tracked shallow delta=%d B (%.2f B/entry)%n",
                    i + 1, heapDeltas[i], trackedDeltas[i], (double) trackedDeltas[i] / DELTA_ENTRIES);
        }
        Arrays.sort(heapDeltas);
        Arrays.sort(trackedDeltas);
        System.out.printf(Locale.ROOT, "  paired medians: whole heap delta=%d B; tracked shallow delta=%d B (%.2f B/entry)%n",
                heapDeltas[SAMPLES / 2], trackedDeltas[SAMPLES / 2], (double) trackedDeltas[SAMPLES / 2] / DELTA_ENTRIES);
    }

    private Snapshot[] samplePair(boolean payload) throws Exception {
        // 每对用同一个引擎；下一对重建，避免上轮扩容的 inbox 表被计入本轮空基线。
        HarnessEngine engine = HarnessFixtures.builder(workspace).programSweepIntervalMs(0).build();
        ProgramInbox inbox = engine.programInbox();
        List<AgentSession> sessions = new ArrayList<>(SESSIONS);
        List<AdmissionGate.Hold> holds = new ArrayList<>(SESSIONS);
        // 验证用的引用数组在基线前分配；入队后只填槽，不扩容。
        List<CompletableFuture<RoundResult>> futures = new ArrayList<>(ENTRIES);
        AtomicInteger renders = new AtomicInteger();
        ProgramRound.Renderer renderer = () -> {
            renders.incrementAndGet();
            return null; // 即使意外派发，也不构造输入或调用模型。
        };
        try {
            Snapshot baseline;
            Snapshot loaded;
            try {
                for (int i = 0; i < SESSIONS; i++) {
                    AgentSession session = engine.getSession("p4-" + i);
                    sessions.add(session);
                    // 用真实受理凭据阻止派发，不装配用户请求或启动模型。
                    AdmissionGate.Hold hold = AdmissionGate.tryAcquire(session, HOLD_TIMEOUT_MS);
                    holds.add(hold);
                    assertTrue(hold.getAsBoolean());
                }
                assertFalse(inbox.hasWork());
                // 先建立每个会话的 Box 与队列；采样仅估计已有 Box 的每条增量。
                enqueue(inbox, sessions, futures, renderer, BASE_ENTRIES_PER_SESSION, payload, renders);
                baseline = snapshot();
                enqueue(inbox, sessions, futures, renderer, ENTRIES_PER_SESSION, payload, renders);
                loaded = snapshot();
                assertEquals(DELTA_ENTRIES, loaded.items - baseline.items, "活对象直方图应包含实际排队条目");
                assertEquals(DELTA_ENTRIES, loaded.rounds - baseline.rounds, "每条排队项保留一个轮次描述");
                assertEquals(DELTA_ENTRIES, loaded.futures - baseline.futures, "每条排队项保留一个 future");
                for (AgentSession session : sessions) {
                    assertTrue(AdmissionGate.isAdmitting(session), "受理占位在测量结束前失效");
                }
                assertEquals(0, renders.get());
            } finally {
                // 先清队列，再释放占位，以免清理时派发。
                try {
                    sessions.forEach(engine::clearPendingPrograms);
                } finally {
                    holds.forEach(AdmissionGate.Hold::close);
                }
            }
            verifyCleanup(engine, sessions, futures);
            assertEquals(0, renders.get());
            return new Snapshot[]{baseline, loaded};
        } finally {
            engine.shutdown();
        }
    }

    private static void enqueue(ProgramInbox inbox, List<AgentSession> sessions,
                                List<CompletableFuture<RoundResult>> futures,
                                ProgramRound.Renderer shared, int entriesPerSession,
                                boolean payload, AtomicInteger renders) {
        for (AgentSession session : sessions) {
            for (int i = 0; i < entriesPerSession; i++) {
                ProgramRound.Renderer renderer = shared;
                if (payload) {
                    // 每条独立捕获自己的提示词（类似 goal / loop 的渲染闭包）
                    String prompt = promptOf(session.getSessionId(), futures.size());
                    renderer = () -> {
                        renders.incrementAndGet();
                        return prompt.isEmpty() ? null : null;
                    };
                }
                CompletableFuture<RoundResult> future = inbox.offer(session, ProgramRound.of("perf", renderer));
                assertFalse(future.isDone(), "offer 没有保持排队");
                futures.add(future);
            }
            assertTrue(inbox.hasWork(session));
        }
    }

    private static String promptOf(String sessionId, int n) {
        StringBuilder b = new StringBuilder(PAYLOAD_CHARS);
        b.append(sessionId).append('#').append(n).append(' ');
        while (b.length() < PAYLOAD_CHARS) {
            b.append('x');
        }
        return b.toString();
    }

    private static void verifyCleanup(HarnessEngine engine, List<AgentSession> sessions,
                                      List<CompletableFuture<RoundResult>> futures) {
        assertEquals(ENTRIES, futures.size());
        Set<CompletableFuture<RoundResult>> distinct = Collections.newSetFromMap(new IdentityHashMap<>());
        for (CompletableFuture<RoundResult> future : futures) {
            assertTrue(distinct.add(future), "多个 offer 返回同一个 future");
            RoundResult terminal = future.getNow(null);
            assertNotNull(terminal, "清理后 future 未结算");
            assertEquals(RoundResult.Reason.CANCELLED, terminal.getReason());
            assertEquals("cleared", terminal.getDropCause());
            assertFalse(terminal.isStarted());
        }
        assertFalse(engine.programInbox().hasWork());
        for (AgentSession session : sessions) {
            assertTrue(engine.isIdle(session), "清理后会话未恢复空闲");
        }
    }

    private static Snapshot snapshot() throws Exception {
        // HotSpot 的默认直方图先进行 GC，只统计存活对象；对象大小不含它所引用的对象。
        // 连取两次用第二次：第一次的全量 GC 先清掉上一轮残留（含上一次直方图文本），压低 Total 的交替波动。
        histogram();
        String histogram = histogram();
        Snapshot snapshot = new Snapshot();
        for (String line : histogram.split("\\R")) {
            String[] columns = line.trim().split("\\s+");
            if (columns.length == 3 && "Total".equals(columns[0])) {
                snapshot.total = Long.parseLong(columns[2]);
                continue;
            }
            if (columns.length < 4 || !columns[0].endsWith(":")) {
                continue;
            }
            snapshot.classBytes.merge(columns[3], Long.parseLong(columns[2]), Long::sum);
            if ((ProgramInbox.class.getName() + "$Item").equals(columns[3])) {
                snapshot.items = Long.parseLong(columns[1]);
            } else if (ProgramRound.class.getName().equals(columns[3])) {
                snapshot.rounds = Long.parseLong(columns[1]);
            } else if (CompletableFuture.class.getName().equals(columns[3])) {
                snapshot.futures = Long.parseLong(columns[1]);
            } else {
                continue;
            }
            snapshot.trackedBytes += Long.parseLong(columns[2]);
        }
        snapshot.heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
        return snapshot;
    }

    private static String histogram() throws Exception {
        return (String) ManagementFactory.getPlatformMBeanServer().invoke(
                new ObjectName("com.sun.management:type=DiagnosticCommand"), "gcClassHistogram",
                new Object[]{new String[0]}, new String[]{String[].class.getName()});
    }

    private static final class Snapshot {
        final Map<String, Long> classBytes = new HashMap<>();
        long total;
        long heap;
        long items;
        long rounds;
        long futures;
        long trackedBytes;
    }
}
