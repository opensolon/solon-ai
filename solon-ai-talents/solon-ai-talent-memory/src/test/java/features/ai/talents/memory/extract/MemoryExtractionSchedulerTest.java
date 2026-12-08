package features.ai.talents.memory.extract;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.talents.memory.extract.MemoryExtractionScheduler;
import org.noear.solon.ai.talents.memory.extract.MemoryTranscript;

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
 * 后台提取调度：游标（积压）、跳过、同一会话只跑一个、失败保留
 */
public class MemoryExtractionSchedulerTest {

    private static List<ChatMessage> turn(String user) {
        return Arrays.asList(ChatMessage.ofUser(user), ChatMessage.ofAssistant("ok"));
    }

    @Test
    public void runsOnlyNewMessagesAndSkipsWithoutProse() throws Exception {
        List<List<ChatMessage>> calls = new ArrayList<>();
        MemoryExtractionScheduler s = new MemoryExtractionScheduler(Runnable::run, (sid, msgs) -> calls.add(new ArrayList<>(msgs)));

        s.schedule("s1", turn("记住 这个 项目 只用 Java 8"), false);
        assertEquals(1, calls.size());
        assertEquals(2, calls.get(0).size());

        s.schedule("s1", turn("好"), false); // 没有像样的用户发言：跳过，且不积压
        assertEquals(1, calls.size());
        assertFalse(s.isBusy("s1"));

        s.schedule("s1", turn("please remember that I prefer tabs"), false);
        assertEquals(2, calls.size());
        assertEquals(2, calls.get(1).size(), "只交新消息，不含上一次处理过的");
    }

    @Test
    public void directMemoryWriteClearsPending() throws Exception {
        AtomicInteger fail = new AtomicInteger(1);
        List<List<ChatMessage>> calls = new ArrayList<>();
        MemoryExtractionScheduler s = new MemoryExtractionScheduler(Runnable::run, (sid, msgs) -> {
            if (fail.getAndDecrement() > 0) {
                throw new IllegalStateException("boom");
            }
            calls.add(new ArrayList<>(msgs));
        });

        s.schedule("s1", turn("记住 这个 项目 只用 Java 8"), false); // 失败：积压保留
        assertTrue(s.isBusy("s1"));

        s.schedule("s1", turn("我 自己 写了 记忆"), true); // 本轮已直接写过：清空积压
        assertFalse(s.isBusy("s1"));
        assertTrue(calls.isEmpty());
    }

    @Test
    public void failureKeepsPendingForNextTurn() throws Exception {
        AtomicInteger fail = new AtomicInteger(1);
        List<List<ChatMessage>> calls = new ArrayList<>();
        MemoryExtractionScheduler s = new MemoryExtractionScheduler(Runnable::run, (sid, msgs) -> {
            if (fail.getAndDecrement() > 0) {
                throw new IllegalStateException("boom");
            }
            calls.add(new ArrayList<>(msgs));
        });

        s.schedule("s1", turn("记住 这个 项目 只用 Java 8"), false);
        assertTrue(calls.isEmpty());
        s.schedule("s1", turn("还有 用 tab 缩进"), false);
        assertEquals(1, calls.size());
        assertEquals(4, calls.get(0).size(), "失败那一批与新消息合并重试");
    }

    @Test
    public void onlyOneRunPerSessionAndBacklogCoalesces() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger concurrent = new AtomicInteger();
            AtomicInteger maxConcurrent = new AtomicInteger();
            List<Integer> sizes = Collections.synchronizedList(new ArrayList<>());
            MemoryExtractionScheduler s = new MemoryExtractionScheduler(pool, (sid, msgs) -> {
                int c = concurrent.incrementAndGet();
                maxConcurrent.accumulateAndGet(c, Math::max);
                sizes.add(msgs.size());
                entered.countDown();
                release.await(5, TimeUnit.SECONDS);
                concurrent.decrementAndGet();
            });

            s.schedule("s1", turn("第一 轮 的 内容 很长"), false);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            s.schedule("s1", turn("第二 轮 的 内容 很长"), false);
            s.schedule("s1", turn("第三 轮 的 内容 很长"), false);
            release.countDown();

            long deadline = System.currentTimeMillis() + 5000;
            while (s.isBusy("s1") && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertFalse(s.isBusy("s1"));
            assertEquals(1, maxConcurrent.get());
            assertEquals(Arrays.asList(2, 4), sizes, "运行期间的两轮合并为一次");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void cancelAndCloseDropBacklog() {
        List<List<ChatMessage>> calls = new ArrayList<>();
        MemoryExtractionScheduler s = new MemoryExtractionScheduler(r -> { /* 不执行：模拟排队 */ },
                (sid, msgs) -> calls.add(msgs));
        s.schedule("s1", turn("第一 轮 的 内容 很长"), false);
        assertTrue(s.isBusy("s1"));
        s.cancel("s1");
        assertFalse(s.isBusy("s1"));

        s.close();
        s.schedule("s2", turn("第一 轮 的 内容 很长"), false);
        assertFalse(s.isBusy("s2"));
        assertTrue(calls.isEmpty());
    }

    @Test
    public void transcriptSkipsInjectedAndCountsWords() {
        ChatMessage injected = ChatMessage.ofUser("项目规范 AGENTS.md 全文 很长很长");
        injected.addMetadata("source", "project_rules");
        List<ChatMessage> msgs = Arrays.asList(injected, ChatMessage.ofUser("ok"), ChatMessage.ofAssistant("回答"));
        assertFalse(MemoryTranscript.hasUserProse(msgs), "注入消息不算用户发言");
        assertEquals(2, MemoryTranscript.countVisible(msgs));

        String text = MemoryTranscript.render(msgs, MemoryTranscript.DEFAULT_MAX_CHARS);
        assertFalse(text.contains("AGENTS.md"));
        assertTrue(text.contains("[user] ok"));
        assertTrue(text.contains("[assistant] 回答"));

        assertFalse(MemoryTranscript.hasUserProse(Collections.singletonList(ChatMessage.ofUser("只用八"))));
        assertFalse(MemoryTranscript.hasUserProse(Collections.singletonList(ChatMessage.ofUser("只用Java8"))), "中文按字、拉丁按词：3 个");
        assertTrue(MemoryTranscript.hasUserProse(Collections.singletonList(ChatMessage.ofUser("只用 Java 8 吧"))));

        String clipped = MemoryTranscript.render(Arrays.asList(ChatMessage.ofUser("aaaa"), ChatMessage.ofUser("bbbb")), 15);
        assertTrue(clipped.contains("bbbb") && !clipped.contains("aaaa"), clipped);
    }
}
