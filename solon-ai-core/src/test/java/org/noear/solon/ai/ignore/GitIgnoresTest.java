/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.ignore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link GitIgnores} 分层求值测试（经公开入口 {@link IgnoreRules#gitignoreMatcher}），并以 git 本身为对照（环境里没有 git 时对照用例跳过）。
 */
public class GitIgnoresTest {

    @TempDir
    Path tmp;

    /** 随机查询：每次新建匹配器（不带遍历根，检查全部上级） */
    private static boolean ignored(Path path, boolean directory) {
        return IgnoreRules.defaults().gitignoreMatcher(null).isIgnored(path, directory);
    }

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private Path repo(String name) throws IOException {
        Path root = Files.createDirectories(tmp.resolve(name));
        Files.createDirectories(root.resolve(".git/info"));
        return root;
    }

    @Test
    void notInRepositoryUsesWalkRootAsAnchor() throws Exception {
        Path ws = Files.createDirectories(tmp.resolve("plain"));
        write(ws.resolve(".gitignore"), "*.log\nbuild/\n");
        write(ws.resolve("a.log"), "x");
        write(ws.resolve("sub/b.log"), "x");
        write(ws.resolve("sub/.gitignore"), "!b.log\n*.tmp\n");
        write(ws.resolve("sub/c.tmp"), "x");

        // 不在 git 仓库内：以遍历根充当规则锚点，只读它及其下各层的 .gitignore
        GitIgnoreMatcher m = IgnoreRules.defaults().gitignoreMatcher(ws);
        assertTrue(m.isIgnored(ws.resolve("a.log"), false), "没有 .git 时 .gitignore 照样生效");
        assertFalse(m.isIgnored(ws.resolve("sub/b.log"), false), "深层取反覆盖上层");
        assertTrue(m.isIgnored(ws.resolve("sub/c.tmp"), false));
        assertTrue(m.isIgnored(ws.resolve("build/x.txt"), false), "父目录被忽略时子项一律忽略");
        assertFalse(m.isIgnored(ws.resolve("src/App.java"), false));

        // 遍历根之上的 .gitignore 不参与（否则会把别人的规则当成自己的）
        write(tmp.resolve(".gitignore"), "*.java\n");
        GitIgnoreMatcher inner = IgnoreRules.defaults().gitignoreMatcher(ws);
        assertFalse(inner.isIgnored(ws.resolve("src/App.java"), false), "锚点之上的规则不生效");
        assertTrue(IgnoreRules.defaults().gitignoreMatcher(tmp).isIgnored(ws.resolve("src/App.java"), false),
                "以更上层为锚点时才生效");

        // 只遍历其中一个子目录时，传入锚点（工作区根）即沿用同一套规则；不传则只读子目录及以下
        write(ws.resolve("src/x.log"), "x");
        assertTrue(IgnoreRules.defaults().gitignoreMatcher(ws, ws.resolve("src")).isIgnored(ws.resolve("src/x.log"), false),
                "以工作区为锚点时，只搜子目录也遵守工作区根的 .gitignore");
        assertFalse(IgnoreRules.defaults().gitignoreMatcher(ws.resolve("src")).isIgnored(ws.resolve("src/x.log"), false),
                "不传锚点时以遍历根为锚点");
        assertFalse(IgnoreRules.defaults().gitignoreMatcher(ws.resolve("sub"), ws.resolve("src"))
                        .isIgnored(ws.resolve("src/x.log"), false), "锚点不是遍历根的上级时退回遍历根");

        // 没有遍历根的随机查询：不在仓库内时一律不忽略
        assertFalse(IgnoreRules.defaults().gitignoreMatcher(null).isIgnored(ws.resolve("a.log"), false),
                "无遍历根且不在仓库内时无从失效，一律不忽略");
    }

    @Test
    void deeperGitignoreOverridesParentAndInfoExcludeIsLowest() throws Exception {
        Path root = repo("r1");
        write(root.resolve(".gitignore"), "*.log\nsecret.txt\n");
        write(root.resolve("sub/.gitignore"), "!keep.log\n");
        write(root.resolve(".git/info/exclude"), "local.txt\n!secret.txt\n");

        assertTrue(ignored(root.resolve("a.log"), false));
        assertTrue(ignored(root.resolve("sub/x.log"), false));
        assertFalse(ignored(root.resolve("sub/keep.log"), false), "深层取反覆盖上层");
        assertTrue(ignored(root.resolve("keep.log"), false), "取反只作用于所在目录之下");
        assertTrue(ignored(root.resolve("local.txt"), false), "info/exclude 生效");
        assertTrue(ignored(root.resolve("secret.txt"), false), ".gitignore 优先于 info/exclude");
        assertFalse(ignored(root.resolve("src/App.java"), false));
    }

    @Test
    void ignoredParentCannotBeReincluded() throws Exception {
        Path root = repo("r2");
        write(root.resolve(".gitignore"), "build/\n!build/keep.txt\n");

        assertTrue(ignored(root.resolve("build"), true));
        assertTrue(ignored(root.resolve("build/keep.txt"), false), "父目录被忽略时取反放不回来");
        assertTrue(ignored(root.resolve("a/build/x.txt"), false), "无中间斜杠：任意深度的 build 目录");
    }

    @Test
    void walkRootItselfAndAncestorsAreNotFiltered() throws Exception {
        Path root = repo("r3");
        write(root.resolve(".gitignore"), "target/\n*.class\n");
        Path target = root.resolve("target");
        write(target.resolve("classes/A.class"), "x");
        write(target.resolve("report.txt"), "x");

        GitIgnoreMatcher all = IgnoreRules.defaults().gitignoreMatcher(null);
        assertTrue(all.isIgnored(target.resolve("report.txt"), false));

        // 显式指定 target 为遍历根：target 本身不算「被忽略的父目录」，其下按自身规则判
        GitIgnoreMatcher explicit = IgnoreRules.defaults().gitignoreMatcher(target);
        assertFalse(explicit.isIgnored(target, true));
        assertFalse(explicit.isIgnored(target.resolve("report.txt"), false));
        assertTrue(explicit.isIgnored(target.resolve("classes/A.class"), false), "子项自身规则照常生效");
    }

    @Test
    void alwaysVisibleDirsOutrankGitignore() throws Exception {
        Path root = repo("r4");
        write(root.resolve(".gitignore"), ".files/\n");
        GitIgnoreMatcher m = IgnoreRules.defaults().alwaysVisible(Collections.singletonList(".files")).gitignoreMatcher(root);

        assertFalse(m.isIgnored(root.resolve(".files"), true));
        assertFalse(m.isIgnored(root.resolve(".files/uploads/a.png"), false), "固定可见目录下的内容也可见");
    }

    @Test
    void nestedRepositoryRestartsRulesButParentStillDecidesItsRoot() throws Exception {
        Path root = repo("r5");
        write(root.resolve(".gitignore"), "*.tmp\nvendored/\n");
        Path nested = root.resolve("lib");
        Files.createDirectories(nested.resolve(".git"));
        write(nested.resolve(".gitignore"), "*.out\n");
        Path vendored = root.resolve("vendored");
        Files.createDirectories(vendored.resolve(".git"));

        assertFalse(ignored(nested.resolve("a.tmp"), false), "子仓库不继承外层规则");
        assertTrue(ignored(nested.resolve("a.out"), false));
        assertTrue(ignored(vendored.resolve("x.txt"), false), "子仓库目录本身由外层决定");
    }

    @Test
    void worktreeGitFileAndCommondirAreResolved() throws Exception {
        Path main = repo("main");
        write(main.resolve(".git/info/exclude"), "wt-local.txt\n");
        Path wtGitDir = Files.createDirectories(main.resolve(".git/worktrees/wt"));
        write(wtGitDir.resolve("commondir"), "../..\n");
        Path wt = Files.createDirectories(tmp.resolve("wt"));
        write(wt.resolve(".git"), "gitdir: " + wtGitDir + "\n");

        assertTrue(ignored(wt.resolve("wt-local.txt"), false),
                "worktree 的 info/exclude 取公共目录下的");
    }

    @Test
    void editingGitignoreTakesEffectOnNextQuery() throws Exception {
        Path root = repo("r6");
        Path gi = root.resolve(".gitignore");
        write(gi, "*.log\n");
        assertTrue(ignored(root.resolve("a.log"), false));

        write(gi, "*.txt\n");
        Files.setLastModifiedTime(gi, FileTime.from(System.currentTimeMillis() + 5000, TimeUnit.MILLISECONDS));
        assertFalse(ignored(root.resolve("a.log"), false), "新内容下一次查询立即生效");
        assertTrue(ignored(root.resolve("a.txt"), false));

        Files.delete(gi);
        assertFalse(ignored(root.resolve("a.txt"), false), "删除后不再生效");
    }

    @Test
    void ignoreRulesCarriesTheSwitch() {
        assertTrue(IgnoreRules.defaults().isRespectGitignore(), "默认遵守 .gitignore");
        assertFalse(IgnoreRules.none().isRespectGitignore(), "none() 不遵守");
        IgnoreRules off = IgnoreRules.defaults().respectGitignore(false);
        assertSame(GitIgnoreMatcher.NONE, off.gitignoreMatcher(tmp));
        assertFalse(off.hideDotNames(false).ignore(Arrays.asList("x")).unignore(Arrays.asList("x"))
                .alwaysVisible(Arrays.asList("y")).alwaysIgnored(Arrays.asList("z")).isRespectGitignore(),
                "派生方法都要保留开关");
    }

    // ---------------------------------------------------------------- 与 git 对照

    private static final String ORACLE_GITIGNORE = String.join("\n",
            "# 注释",
            "*.log",
            "!important.log",
            "/root-only.txt",
            "build/",
            "!build/keep.txt",
            "docs/**/*.tmp",
            "**/cache",
            "abc/**",
            "*.[oa]",
            "file[0-9].txt",
            "trailing.txt   ",
            "space\\ name.txt",
            "\\#hash.txt",
            "\\!bang.txt",
            "a?c.md",
            "nested/deep/",
            "");

    private static final String[] ORACLE_FILES = {
            "a.log", "important.log", "x/important.log", "x/y/z.log",
            "root-only.txt", "x/root-only.txt",
            "build/out.bin", "build/keep.txt", "src/build/o.txt", "buildx/o.txt",
            "docs/a.tmp", "docs/x/y/b.tmp", "docs/c.txt", "other/docs/d.tmp",
            "cache/c1", "x/cache/c2", "x/cachex/c3",
            "abc/one", "abc/x/two", "abcd/three",
            "m.o", "m.a", "m.c",
            "file1.txt", "filex.txt",
            "trailing.txt", "space name.txt", "#hash.txt", "!bang.txt",
            "abc.md", "x/aXc.md", "ac.md",
            "nested/deep/f.txt", "nested/deepx/f.txt", "y/nested/deep/g.txt",
            "sub/sub.out", "sub/keep.out", "sub/a.log", "sub/again.log",
            "src/main/App.java", "README.md"
    };

    @Test
    void matchesGitItself() throws Exception {
        assumeTrue(gitAvailable(), "环境里没有 git，跳过对照");
        Path root = Files.createDirectories(tmp.resolve("oracle"));
        Path home = Files.createDirectories(tmp.resolve("home"));
        git(root, home, "init", "-q");
        git(root, home, "config", "core.ignorecase", "false");

        write(root.resolve(".gitignore"), ORACLE_GITIGNORE);
        write(root.resolve("sub/.gitignore"), "*.out\n!keep.out\n!again.log\n");
        write(root.resolve(".git/info/exclude"), "README.md\n");
        for (String f : ORACLE_FILES) {
            write(root.resolve(f), "x");
        }

        TreeSet<String> expected = new TreeSet<>(Arrays.asList(
                git(root, home, "ls-files", "--others", "--ignored", "--exclude-standard", "-z").split("\0")));
        expected.remove("");
        assertTrue(expected.size() >= 20, "对照样本太少，可能 git 没有读到规则: " + expected);
        assertTrue(expected.size() < ORACLE_FILES.length, "对照样本必须同时包含不被忽略的文件");

        TreeSet<String> actual = new TreeSet<>();
        GitIgnoreMatcher m = IgnoreRules.defaults().gitignoreMatcher(root);
        for (String f : listFiles(root)) {
            if (m.isIgnored(root.resolve(f), false)) {
                actual.add(f);
            }
        }
        assertEquals(expected, actual, "判定结果必须与 git ls-files --others --ignored 一致");

        // 按目录记忆不得依赖查询顺序：倒序、且先查深层目录，结果相同
        List<String> reversed = listFiles(root);
        Collections.reverse(reversed);
        GitIgnoreMatcher fresh = IgnoreRules.defaults().gitignoreMatcher(root);
        assertTrue(fresh.isIgnored(root.resolve("build"), true));
        assertFalse(fresh.isIgnored(root.resolve("src/main"), true));
        TreeSet<String> again = new TreeSet<>();
        for (String f : reversed) {
            if (fresh.isIgnored(root.resolve(f), false)) {
                again.add(f);
            }
        }
        assertEquals(expected, again);
    }

    /**
     * 已跟踪的文件永不被忽略（与 git 一致）：{@code git add -f} 进来的文件不因命中规则而变灰。
     * 目录里有已跟踪的文件时目录本身也不算被忽略；git add -N（扩展标志）与子模块（gitlink）同样算已跟踪；
     * 索引两种常用格式（v2 / v4）都要对。
     */
    @Test
    void trackedFilesAreNeverIgnored() throws Exception {
        assumeTrue(gitAvailable(), "环境里没有 git，跳过对照");
        Path root = Files.createDirectories(tmp.resolve("tracked"));
        Path home = Files.createDirectories(tmp.resolve("home"));
        git(root, home, "init", "-q");
        git(root, home, "config", "core.ignorecase", "false");
        write(root.resolve("README.md"), "x");
        write(root.resolve("README.ar.md"), "x");
        write(root.resolve("notes.md"), "x");
        write(root.resolve("build/keep.txt"), "x");
        write(root.resolve("build/other.txt"), "x");
        write(root.resolve("src/App.java"), "x");
        write(root.resolve("intent.md"), "x");
        write(root.resolve("zz.md"), "x");
        Files.createDirectories(root.resolve("vendor"));
        write(root.resolve(".gitignore"), "*.md\nbuild/\nvendor/\n");
        git(root, home, "add", "-f", "README.md", "README.ar.md", "build/keep.txt", "src/App.java");
        // add -N 的条目带扩展标志（v3 起），排在它后面的 zz.md 用来验证解析没有错位
        git(root, home, "add", "-f", "-N", "intent.md");
        git(root, home, "add", "-f", "zz.md");
        // 子模块在外层索引里是一条 gitlink（mode 160000），名字就是目录名
        git(root, home, "update-index", "--add", "--cacheinfo",
                "160000,1111111111111111111111111111111111111111,vendor");

        for (String version : new String[]{"2", "4"}) {
            git(root, home, "update-index", "--index-version", version);

            TreeSet<String> expected = new TreeSet<>(Arrays.asList(
                    git(root, home, "ls-files", "--others", "--ignored", "--exclude-standard", "-z").split("\0")));
            expected.remove("");
            assertEquals(new TreeSet<>(Arrays.asList("notes.md", "build/other.txt")), expected,
                    "对照前提：已跟踪的不在被忽略里（index v" + version + "）");

            GitIgnoreMatcher m = IgnoreRules.defaults().gitignoreMatcher(root);
            assertFalse(m.isIgnored(root.resolve("README.md"), false), "被跟踪的 README.md 不能被判成忽略");
            assertFalse(m.isIgnored(root.resolve("README.ar.md"), false), "同上");
            assertFalse(m.isIgnored(root.resolve("build/keep.txt"), false), "被跟踪的文件在忽略目录里也不忽略");
            assertFalse(m.isIgnored(root.resolve("build"), true), "目录里有被跟踪的文件时不算被忽略");
            assertTrue(m.isIgnored(root.resolve("notes.md"), false), "未跟踪且命中规则的照常忽略");
            assertTrue(m.isIgnored(root.resolve("build/other.txt"), false));
            assertFalse(m.isIgnored(root.resolve("src/App.java"), false));
            assertFalse(m.isIgnored(root.resolve("intent.md"), false), "git add -N 的条目也算已跟踪");
            assertFalse(m.isIgnored(root.resolve("zz.md"), false), "扩展标志之后的条目解析不能错位");
            assertFalse(m.isIgnored(root.resolve("vendor"), true), "已登记的子模块目录不算被忽略");

            TreeSet<String> actual = new TreeSet<>();
            for (String f : listFiles(root)) {
                if (m.isIgnored(root.resolve(f), false)) {
                    actual.add(f);
                }
            }
            assertEquals(expected, actual, "判定结果必须与 git ls-files --others --ignored 一致（index v" + version + "）");
        }
    }

    /**
     * 链接工作树（git worktree）各有一份索引，info/exclude 则在公共目录：两者不能取错。
     */
    @Test
    void worktreeUsesItsOwnIndex() throws Exception {
        assumeTrue(gitAvailable(), "环境里没有 git，跳过对照");
        Path main = Files.createDirectories(tmp.resolve("wt-main"));
        Path home = Files.createDirectories(tmp.resolve("home"));
        git(main, home, "init", "-q");
        write(main.resolve(".gitignore"), "*.md\n");
        write(main.resolve("a.md"), "x");
        write(main.resolve(".git/info/exclude"), "local.txt\n");
        git(main, home, "add", "-f", "a.md", ".gitignore");
        git(main, home, "-c", "user.email=a@b", "-c", "user.name=a", "commit", "-q", "-m", "init");
        Path wt = tmp.resolve("wt-linked");
        git(main, home, "worktree", "add", "-q", "-b", "wt", wt.toString());
        write(wt.resolve("wt.md"), "x");
        write(wt.resolve("other.md"), "x");
        write(wt.resolve("local.txt"), "x");
        git(wt, home, "add", "-f", "wt.md");

        GitIgnoreMatcher m = IgnoreRules.defaults().gitignoreMatcher(wt);
        assertFalse(m.isIgnored(wt.resolve("a.md"), false), "提交过的文件在工作树索引里");
        assertFalse(m.isIgnored(wt.resolve("wt.md"), false), "只在工作树里 add 的文件不能按主仓库索引判");
        assertTrue(m.isIgnored(wt.resolve("other.md"), false));
        assertTrue(m.isIgnored(wt.resolve("local.txt"), false), "info/exclude 取公共目录下的");
    }

    private static List<String> listFiles(Path root) throws IOException {
        List<String> out = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                return ".git".equals(String.valueOf(dir.getFileName())) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                out.add(root.relativize(file).toString().replace('\\', '/'));
                return FileVisitResult.CONTINUE;
            }
        });
        return out;
    }

    private static boolean gitAvailable() {
        try {
            Process p = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            drain(p.getInputStream());
            return p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** 隔离全局/系统配置与全局 excludes，保证只比对仓库内的规则 */
    private static String git(Path dir, Path home, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(Arrays.asList(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
        Map<String, String> env = pb.environment();
        env.put("HOME", home.toString());
        env.put("XDG_CONFIG_HOME", home.toString());
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("GIT_CONFIG_GLOBAL", home.resolve("gitconfig").toString());
        Process p = pb.start();
        String out = drain(p.getInputStream());
        drain(p.getErrorStream());
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "git 超时");
        assertEquals(0, p.exitValue(), "git " + cmd + " 失败");
        return out;
    }

    private static String drain(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
