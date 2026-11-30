package org.noear.solon.ai.talents.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.mount.MountManager;
import org.noear.solon.ai.util.IgnoreRules;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 终端文件工具遵守 .gitignore（参照 ripgrep / opencode）：递归 ls/grep/glob 跳过被忽略的条目，
 * 显式指定的搜索根本身不过滤；关闭开关后照常可见。
 */
class TerminalGitignoreTest {

    @TempDir
    Path tmp;

    private Path ws;
    private TerminalTalent talent;

    private void write(String rel, String text) throws Exception {
        Path file = ws.resolve(rel);
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private void setUp() throws Exception {
        ws = Files.createDirectories(tmp.resolve("ws")).toRealPath();
        Files.createDirectories(ws.resolve(".git"));
        write(".gitignore", "out/\n*.secret\n");
        write("src/App.java", "needle");
        write("out/gen.java", "needle");
        write("conf/db.secret", "needle");
        talent = new TerminalTalent(new MountManager(ws.toString()));
    }

    private String grep(String path) throws Exception {
        return talent.grep("needle", path, null, ws.toString(), null).getContent();
    }

    @Test
    void recursiveToolsSkipGitignoredEntries() throws Exception {
        setUp();

        String grep = grep(".");
        assertTrue(grep.contains("App.java"), grep);
        assertFalse(grep.contains("gen.java"), "被忽略的目录不搜: " + grep);
        assertFalse(grep.contains("db.secret"), "被忽略的文件不搜: " + grep);

        String glob = talent.glob("**/*", ".", ws.toString(), null).getContent();
        assertTrue(glob.contains("App.java"), glob);
        assertFalse(glob.contains("gen.java"), glob);
        assertFalse(glob.contains("db.secret"), glob);
        assertFalse(talent.glob("out/**/*.java", ".", ws.toString(), null).getContent().contains("gen.java"),
                "字面前缀目录被忽略时也没有结果");

        String ls = talent.ls(".", true, false, ws.toString(), null).getContent();
        assertTrue(ls.contains("src"), ls);
        assertFalse(ls.contains("out"), ls);
        assertFalse(ls.contains("db.secret"), ls);
    }

    @Test
    void explicitRootIsNotFiltered() throws Exception {
        setUp();

        assertTrue(grep("out").contains("gen.java"), "显式指定被忽略的目录时照常搜索");
        assertTrue(talent.ls("out", false, false, ws.toString(), null).getContent().contains("gen.java"));
        assertTrue(talent.read("conf/db.secret", null, null, ws.toString(), null).getContent().contains("needle"),
                "按路径读取不受影响");
    }

    @Test
    void switchOffRestoresEverything() throws Exception {
        setUp();
        talent.setIgnoreRules(IgnoreRules.defaults().respectGitignore(false));

        String grep = grep(".");
        assertTrue(grep.contains("gen.java"), grep);
        assertTrue(grep.contains("db.secret"), grep);
    }
}
