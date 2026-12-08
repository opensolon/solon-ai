package org.noear.solon.ai.harness.extension.memory;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 后台提取调度（与 ZCode 同一机制）：最新快照、累计新消息数（游标）、跳过、同一会话只跑一个、失败不推进
 */
public class MemoryExtractionSchedulerTest {

    /** 记一次提取：快照与「最近约 N 条」 */
    private static String call(String snapshot, int count) {
        return snapshot + "#" + count;
    }

    @Test
    public void countsOnlyNewMessagesAndSkipsWithoutProse() {
        List<String> calls = new ArrayList<>();
        MemoryExtractionScheduler<String> s = new MemoryExtractionScheduler<>(Runnable::run,
                (sid, snap, n) -> calls.add(call(snap, n)));

        s.schedule("s1", "t1", 2, true, false);
        assertEquals(Collections.singletonList("t1#2"), calls);

        s.schedule("s1", "t2", 2, false, false); // 没有像样的用户发言：跳过（游标推进）
        assertEquals(1, calls.size());
        assertFalse(s.isBusy("s1"));

        s.schedule("s1", "t3", 4, true, false);
        assertEquals(Arrays.asList("t1#2", "t3#4"), calls, "只数游标之后的：跳过的那一轮不再计入");
    }

    @Test
    public void directMemoryWriteAdvancesCursor() {
        AtomicInteger fail = new AtomicInteger(1);
        List<String> calls = new ArrayList<>();
        MemoryExtractionScheduler<String> s = new MemoryExtractionScheduler<>(Runnable::run, (sid, snap, n) -> {
            if (fail.getAndDecrement() > 0) {
                throw new IllegalStateException("boom");
            }
            calls.add(call(snap, n));
        });

        s.schedule("s1", "t1", 2, true, false); // 失败：不推进
        assertTrue(s.isBusy("s1"));

        s.schedule("s1", null, 0, false, true); // 本轮已直接写过：视为已处理
        assertFalse(s.isBusy("s1"));

        s.schedule("s1", "t3", 2, true, false);
        assertEquals(Collections.singletonList("t3#2"), calls, "直接写之前的不再计入");
    }

    @Test
    public void failureKeepsCursorAndRetriesWithNextSnapshot() {
        AtomicInteger fail = new AtomicInteger(1);
        List<String> calls = new ArrayList<>();
        MemoryExtractionScheduler<String> s = new MemoryExtractionScheduler<>(Runnable::run, (sid, snap, n) -> {
            if (fail.getAndDecrement() > 0) {
                throw new IllegalStateException("boom");
            }
            calls.add(call(snap, n));
        });

        s.schedule("s1", "t1", 2, true, false);
        assertTrue(calls.isEmpty());

        // 下一轮的快照是完整上下文（含 t1 的消息），计数累加；发言标记保留（t2 本身没有像样的发言也照样提取）
        s.schedule("s1", "t2", 2, false, false);
        assertEquals(Collections.singletonList("t2#4"), calls);
        assertFalse(s.isBusy("s1"));
    }

    @Test
    public void onlyOneRunPerSessionAndLatestSnapshotWins() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger concurrent = new AtomicInteger();
            AtomicInteger maxConcurrent = new AtomicInteger();
            List<String> calls = Collections.synchronizedList(new ArrayList<>());
            MemoryExtractionScheduler<String> s = new MemoryExtractionScheduler<>(pool, (sid, snap, n) -> {
                int c = concurrent.incrementAndGet();
                maxConcurrent.accumulateAndGet(c, Math::max);
                calls.add(call(snap, n));
                entered.countDown();
                release.await(5, TimeUnit.SECONDS);
                concurrent.decrementAndGet();
            });

            s.schedule("s1", "t1", 2, true, false);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            s.schedule("s1", "t2", 2, true, false);
            s.schedule("s1", "t3", 2, false, false);
            assertTrue(s.isRunning());
            release.countDown();

            long deadline = System.currentTimeMillis() + 5000;
            while (s.isBusy("s1") && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertFalse(s.isBusy("s1"));
            assertFalse(s.isRunning());
            assertEquals(1, maxConcurrent.get());
            assertEquals(Arrays.asList("t1#2", "t3#4"), calls, "运行期间的两轮合并为一次，用最新快照");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void cancelAndCloseDropPending() {
        List<String> calls = new ArrayList<>();
        MemoryExtractionScheduler<String> s = new MemoryExtractionScheduler<>(r -> { /* 不执行：模拟排队 */ },
                (sid, snap, n) -> calls.add(snap));
        s.schedule("s1", "t1", 2, true, false);
        assertTrue(s.isBusy("s1"));
        s.cancel("s1");
        assertFalse(s.isBusy("s1"));

        s.close();
        s.schedule("s2", "t1", 2, true, false);
        assertFalse(s.isBusy("s2"));
        assertTrue(calls.isEmpty());
    }
}
