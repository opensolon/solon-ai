package features.ai.mount;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.mount.source.ClasspathMountSource;
import org.noear.solon.ai.mount.source.FileMountSource;
import org.noear.solon.ai.mount.source.FindOptions;
import org.noear.solon.ai.mount.source.InMemoryMountSource;
import org.noear.solon.ai.mount.source.MountEntry;
import org.noear.solon.ai.mount.source.MountSource;
import org.noear.solon.ai.mount.source.WriteOptions;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FindOptions.Builder#skipDirectory}：命中的目录不返回、不进入，并且在数量上限之前就剪掉。
 */
public class FindSkipDirectoryTest {
    @TempDir
    Path tempDir;

    @Test
    public void fileSourcePrunesDuringTraversal() throws Exception {
        for (int i = 0; i < 50; i++) {
            write(tempDir.resolve("a/node_modules/p" + i + "/x.js"));
        }
        write(tempDir.resolve("a/src/App.java"));
        write(tempDir.resolve("node_modules.txt"));

        assertSkipped(FileMountSource.of(tempDir));
    }

    @Test
    public void inMemorySourceSkipsTheSameWay() throws Exception {
        InMemoryMountSource source = new InMemoryMountSource();
        for (int i = 0; i < 50; i++) {
            write(source, "a/node_modules/p" + i + "/x.js");
        }
        write(source, "a/src/App.java");
        write(source, "node_modules.txt");

        assertSkipped(source);
    }

    @Test
    public void classpathSourcePrunesDuringTraversal() throws Exception {
        ClasspathMountSource source = ClasspathMountSource.of(
                Thread.currentThread().getContextClassLoader(), "test-skip/skills");

        // 上限只有 3：不剪枝的话 node_modules 下的条目会先占满
        List<MountEntry> files = source.find("", FindOptions.builder().filesOnly(true).maxEntries(3)
                .skipDirectory("node_modules"::equals).build());
        List<String> paths = new ArrayList<>();
        for (MountEntry e : files) {
            paths.add(e.getPath());
        }
        assertTrue(paths.contains("demo/scripts/run.sh"), paths.toString());
        assertTrue(paths.contains("node_modules.txt"), "只按目录判定，同名文件照常返回: " + paths);
        for (String p : paths) {
            assertFalse(p.contains("node_modules/"), paths.toString());
        }

        List<MountEntry> dirs = source.find("", FindOptions.builder().directoriesOnly(true)
                .skipDirectory("node_modules"::equals).build());
        for (MountEntry e : dirs) {
            assertFalse(e.getPath().contains("node_modules"), "被跳过的目录本身也不返回: " + e.getPath());
        }

        // 起点本身不受影响
        assertEquals(2, source.find("demo/node_modules", FindOptions.builder().filesOnly(true)
                .skipDirectory("node_modules"::equals).build()).size());
    }

    private static void assertSkipped(MountSource source) throws Exception {
        // 上限只有 3：不剪枝的话 node_modules 下的文件会先占满
        List<MountEntry> files = source.find("", FindOptions.builder().filesOnly(true).maxEntries(3)
                .skipDirectory("node_modules"::equals).build());
        List<String> paths = new ArrayList<>();
        for (MountEntry e : files) {
            paths.add(e.getPath());
        }
        assertTrue(paths.contains("a/src/App.java"), paths.toString());
        assertTrue(paths.contains("node_modules.txt"), "只按目录判定，同名文件照常返回: " + paths);
        for (String p : paths) {
            assertFalse(p.contains("node_modules/"), paths.toString());
        }

        List<MountEntry> dirs = source.find("", FindOptions.builder().directoriesOnly(true)
                .skipDirectory("node_modules"::equals).build());
        for (MountEntry e : dirs) {
            assertFalse(e.getPath().contains("node_modules"), "被跳过的目录本身也不返回: " + e.getPath());
        }

        // 起点本身不受影响
        assertEquals(50, source.find("a/node_modules", FindOptions.builder().filesOnly(true)
                .skipDirectory("node_modules"::equals).build()).size());
    }

    private static void write(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, "x".getBytes(StandardCharsets.UTF_8));
    }

    private static void write(InMemoryMountSource source, String path) throws Exception {
        try (OutputStream out = source.openWrite(path, WriteOptions.replace())) {
            out.write("x".getBytes(StandardCharsets.UTF_8));
        }
    }
}
