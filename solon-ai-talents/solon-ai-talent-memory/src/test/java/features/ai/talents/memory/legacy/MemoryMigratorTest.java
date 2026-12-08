package features.ai.talents.memory.legacy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.mount.source.FileMountSource;
import org.noear.solon.ai.mount.source.MountSource;
import org.noear.solon.ai.talents.memory.MemoryManifestEntry;
import org.noear.solon.ai.talents.memory.MemoryScope;
import org.noear.solon.ai.talents.memory.MemoryStore;
import org.noear.solon.ai.talents.memory.legacy.MemoryMigrator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 旧版 Md 记忆迁移为新格式
 */
public class MemoryMigratorTest {
    private static final DateTimeFormatter T = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @TempDir
    Path tmp;

    /** 与 4.2 MemoryMdData#buildMdContent 写出的格式一致 */
    private static String legacy(String storeKey, int importance, int ttl, LocalDateTime storedAt, String content) {
        return "---\n"
                + "name: \"" + storeKey + "\"\n"
                + "time: \"" + storedAt.format(T) + "\"\n"
                + "importance: " + importance + "\n"
                + "ttl: " + ttl + "\n"
                + "stored_at: \"" + storedAt.format(T) + "\"\n"
                + "scope: \"local\"\n"
                + "---\n\n" + content + "\n";
    }

    @Test
    public void migratesSharedLiveEntriesAndBacksUpEverything() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("mem"));
        LocalDateTime now = LocalDateTime.now();
        Files.write(dir.resolve("shared__Java 项目规约.md"), legacy("shared__Java 项目规约", 10, -1, now.minusDays(400), "写 java 代码时，不要用全类名。\n第二行").getBytes("UTF-8"));
        Files.write(dir.resolve("shared__old-note.md"), legacy("shared__old-note", 3, 604800, now.minusDays(30), "过期的").getBytes("UTF-8"));
        Files.write(dir.resolve("sess-1__private.md"), legacy("sess-1__private", 6, 2592000, now, "会话隔离留下的").getBytes("UTF-8"));
        Files.write(dir.resolve("keep.md"), "---\nname: keep\ndescription: 已是新格式\n---\nx\n".getBytes("UTF-8"));

        MountSource src = FileMountSource.of(dir);
        assertEquals(1, MemoryMigrator.migrateIfNeeded(src, "project"));

        String backup = ".legacy-" + LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        assertTrue(Files.exists(dir.resolve(backup).resolve("shared__Java 项目规约.md")));
        assertTrue(Files.exists(dir.resolve(backup).resolve("shared__old-note.md")));
        assertTrue(Files.exists(dir.resolve(backup).resolve("sess-1__private.md")));
        assertFalse(Files.exists(dir.resolve("shared__old-note.md")));
        assertTrue(Files.exists(dir.resolve("keep.md")), "新格式文件不动");
        assertTrue(Files.exists(dir.resolve(MemoryMigrator.MARKER)));

        try (Stream<Path> s = Files.list(dir)) {
            List<String> names = s.map(p -> p.getFileName().toString()).sorted().collect(Collectors.toList());
            assertTrue(names.contains("Java-项目规约.md"), names.toString());
        }

        String index = new String(Files.readAllBytes(dir.resolve("MEMORY.md")), "UTF-8");
        assertEquals("- [Java 项目规约](Java-项目规约.md) — 写 java 代码时，不要用全类名。\n", index);

        List<MemoryManifestEntry> list = new MemoryStore(src, null).scanManifest(MemoryScope.WORKSPACE);
        MemoryManifestEntry e = list.stream().filter(x -> x.getPath().equals("Java-项目规约.md")).findFirst().get();
        assertEquals("Java 项目规约", e.getName());
        assertEquals("project", e.getType());
        assertEquals("写 java 代码时，不要用全类名。", e.getDescription());
        String body = src.readStringOrNull("Java-项目规约.md");
        assertTrue(body.contains("写 java 代码时，不要用全类名。\n第二行"), body);

        // 可重复执行：有标记即跳过
        assertEquals(0, MemoryMigrator.migrateIfNeeded(src, "project"));
    }

    @Test
    public void appendsToExistingIndexAndAvoidsNameClash() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("mem2"));
        Files.write(dir.resolve("MEMORY.md"), "- [style](style.md) — 已有\n".getBytes("UTF-8"));
        Files.write(dir.resolve("style.md"), "---\nname: style\ndescription: 已有\n---\nx\n".getBytes("UTF-8"));
        Files.write(dir.resolve("shared__style.md"), legacy("shared__style", 8, 2592000, LocalDateTime.now(), "用 tab").getBytes("UTF-8"));

        MountSource src = FileMountSource.of(dir);
        assertEquals(1, MemoryMigrator.migrateIfNeeded(src, "user"));
        assertTrue(Files.exists(dir.resolve("style-2.md")));
        String index = new String(Files.readAllBytes(dir.resolve("MEMORY.md")), "UTF-8");
        assertEquals("- [style](style.md) — 已有\n- [style](style-2.md) — 用 tab\n", index);
    }

    /**
     * 多个工作区同时打开时会并发迁移同一个用户级目录（各自 new 的来源）：只迁一次，索引不重复
     */
    @Test
    public void concurrentMigrationOfSameDirectoryRunsOnce() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("mem-concurrent"));
        LocalDateTime now = LocalDateTime.now();
        for (int i = 0; i < 20; i++) {
            Files.write(dir.resolve("shared__k" + i + ".md"), legacy("shared__k" + i, 6, 2592000, now, "内容 " + i).getBytes("UTF-8"));
        }

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return MemoryMigrator.migrateIfNeeded(FileMountSource.of(dir), "user");
                }));
            }
            start.countDown();
            int total = 0;
            for (Future<Integer> f : results) {
                total += f.get();
            }
            assertEquals(20, total, "只有一个线程真正迁移");
        } finally {
            pool.shutdownNow();
        }

        List<String> lines = Files.readAllLines(dir.resolve("MEMORY.md"));
        assertEquals(20, lines.size(), lines.toString());
    }

    @Test
    public void nothingToMigrateLeavesNoMarker() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("mem3"));
        Files.write(dir.resolve("a.md"), "---\nname: a\n---\nx\n".getBytes("UTF-8"));
        assertEquals(0, MemoryMigrator.migrateIfNeeded(FileMountSource.of(dir), "project"));
        assertFalse(Files.exists(dir.resolve(MemoryMigrator.MARKER)));
    }
}
