package org.noear.solon.ai.talents.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.mount.MountManager;
import org.noear.solon.ai.ignore.IgnoreRules;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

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

    /**
     * 排除表只管目录：名为 build 的文件（无扩展名构建脚本）递归 grep/glob/ls 都能看到。
     */
    @Test
    void ignoreListDoesNotHideSameNamedFiles() throws Exception {
        setUp();
        // 框架默认表只有版本库目录；排除表里的名字由宿主显式追加
        talent.setIgnoreRules(IgnoreRules.defaults().ignore(Arrays.asList("build", "target")));
        write("build", "needle");
        write("target/classes/T.java", "needle");

        String grep = grep(".");
        assertTrue(grep.contains("build:"), "grep 应搜到名为 build 的文件: " + grep);
        assertFalse(grep.contains("T.java"), "同名目录仍跳过: " + grep);
        String glob = talent.glob("*", ".", ws.toString(), null).getContent();
        assertTrue(Arrays.asList(glob.split("\n")).contains("[FILE] build"), glob);
        String ls = talent.ls(".", false, false, ws.toString(), null).getContent();
        assertTrue(ls.contains("[FILE] build"), ls);
        assertFalse(ls.contains("target"), ls);
        assertTrue(talent.ls(".", true, false, ws.toString(), null).getContent().contains("build"));
    }

    /**
     * 名字规则与 .gitignore 同口径：显式指定的搜索根及其上级不按排除表过滤（递归搜索照常跳过）；
     * 固定忽略的名字（宿主锁定的版本库目录）即使显式指定也挡住。
     */
    @Test
    void explicitRootUnderIgnoredNameIsSearchable() throws Exception {
        setUp();
        // 框架默认表只有版本库目录；这里由宿主显式追加依赖目录
        talent.setIgnoreRules(IgnoreRules.defaults().ignore(Arrays.asList("node_modules")));
        write("node_modules/pkg/index.js", "needle");
        write("node_modules/pkg/lib/util.js", "needle");

        assertFalse(grep(".").contains("index.js"), "递归搜索仍跳过排除表里的目录");
        assertTrue(grep("node_modules/pkg").contains("index.js"), "显式指定时照常搜索");
        assertTrue(grep("node_modules/pkg/index.js").contains("index.js"), "显式指定文件时照常搜索");
        assertTrue(talent.glob("**/*.js", "node_modules/pkg", ws.toString(), null).getContent().contains("util.js"));
        assertTrue(talent.glob("lib/*.js", "node_modules/pkg", ws.toString(), null).getContent().contains("util.js"),
                "字面前缀路径同样可用");
        assertTrue(talent.ls("node_modules/pkg", false, false, ws.toString(), null).getContent().contains("index.js"));
        assertTrue(talent.ls("node_modules/pkg", true, false, ws.toString(), null).getContent().contains("util.js"));
        // 显式根之下的排除项照常跳过
        write("node_modules/pkg/node_modules/dep/dep.js", "needle");
        assertFalse(grep("node_modules/pkg").contains("dep.js"), "显式根之下仍按名字跳过");

        // 固定忽略：显式指定也挡住（.git 另有沙盒强制拒绝，这里用普通目录名验证规则本身）
        write("locked/hooks/pre-commit", "needle");
        talent.setIgnoreRules(IgnoreRules.defaults().alwaysIgnored(Collections.singletonList("locked")));
        assertFalse(grep("locked/hooks").contains("pre-commit"), "固定忽略的目录显式指定也不搜");
        assertFalse(talent.ls("locked/hooks", false, false, ws.toString(), null).getContent().contains("pre-commit"));
        assertFalse(talent.glob("**/*", "locked", ws.toString(), null).getContent().contains("pre-commit"));
        assertTrue(grep("node_modules/pkg").contains("index.js"), "非固定项不受影响");
    }

    @Test
    void switchOffRestoresEverything() throws Exception {
        setUp();
        talent.setIgnoreRules(IgnoreRules.defaults().respectGitignore(false));

        String grep = grep(".");
        assertTrue(grep.contains("gen.java"), grep);
        assertTrue(grep.contains("db.secret"), grep);
    }

    /**
     * 不在 git 仓库内（没有 .git）也遵守 .gitignore：以搜索根为锚点读它及其下各层的规则。
     */
    @Test
    void gitignoreAppliesOutsideRepository() throws Exception {
        ws = Files.createDirectories(tmp.resolve("plain")).toRealPath();
        write(".gitignore", "out/\n*.secret\n");
        write("src/App.java", "needle");
        write("out/gen.java", "needle");
        write("conf/db.secret", "needle");
        talent = new TerminalTalent(new MountManager(ws.toString()));

        String grep = grep(".");
        assertTrue(grep.contains("App.java"), grep);
        assertFalse(grep.contains("gen.java"), "没有 .git 也跳过被忽略的目录: " + grep);
        assertFalse(grep.contains("db.secret"), "没有 .git 也跳过被忽略的文件: " + grep);
        assertFalse(talent.glob("**/*", ".", ws.toString(), null).getContent().contains("gen.java"));
        // 只搜子目录时仍以工作区根为锚点：根目录 .gitignore 里的 *.secret 照样生效
        assertFalse(grep("conf").contains("db.secret"), "显式搜子目录也遵守工作区根的规则: " + grep("conf"));
        assertFalse(talent.ls("conf", true, false, ws.toString(), null).getContent().contains("db.secret"));
    }
}
