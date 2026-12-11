/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.talents.cli;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.mount.MountManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 沙盒允许访问用户目录时的 ~ 路径：
 * <ul>
 *   <li>ls / glob / grep 能列出内容，列出的路径是 ~/ 形式（不出现 ../），可直接交给 read；</li>
 *   <li>用户目录下的强制保护文件仍然不可见；</li>
 *   <li>以用户目录为边界：~/.. 与指向目录外的符号链接都拒绝，非 ~/ 形式的 ~xxx 不享有用户目录豁免。</li>
 * </ul>
 */
class TerminalUserHomeWalkTest {
    @TempDir
    Path tmp;

    private String oldHome;
    private TerminalTalent talent;

    @BeforeEach
    void setUp() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        Path docs = Files.createDirectories(home.resolve("docs"));
        Files.write(docs.resolve("a.txt"), "alpha\n".getBytes(StandardCharsets.UTF_8));
        Files.write(docs.resolve(".bashrc"), "alpha\n".getBytes(StandardCharsets.UTF_8));

        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Files.write(outside.resolve("secret.txt"), "alpha\n".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(home.resolve("link"), outside);

        oldHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());

        talent = new TerminalTalent(new MountManager(ws.toString()));
        talent.setSandboxEnabled(true);
        talent.setSandboxAllowUserHome(true);
    }

    @AfterEach
    void tearDown() {
        System.setProperty("user.home", oldHome);
    }

    @Test
    void lsListsUserHomeDir() throws Exception {
        String out = okContent(talent.ls("~/docs", null, true, null, "zh"));
        assertTrue(out.contains("~/docs/a.txt"), out);
        assertFalse(out.contains(".bashrc"), out);
        assertNoParentSegment(out);
        assertFalse(talent.read("~/docs/a.txt", null, null, null, "zh").isError());
    }

    @Test
    void globFindsInUserHomeDir() throws Exception {
        String out = okContent(talent.glob("*.txt", "~/docs", null, "zh"));
        assertTrue(out.contains("~/docs/a.txt"), out);
        assertNoParentSegment(out);
    }

    @Test
    void grepSearchesUserHomeDir() throws Exception {
        String out = okContent(talent.grep("alpha", "~/docs", null, null, "zh"));
        assertTrue(out.contains("~/docs/a.txt"), out);
        assertFalse(out.contains(".bashrc"), out);
        assertNoParentSegment(out);
    }

    @Test
    void parentEscapeFromUserHomeIsDenied() {
        assertThrows(CliSecurityException.class, () -> talent.read("~/../outside/secret.txt", null, null, null, "zh"));
        assertThrows(CliSecurityException.class, () -> talent.ls("~/..", null, null, null, "zh"));
        assertThrows(CliSecurityException.class, () -> talent.grep("alpha", "~/../outside", null, null, "zh"));
    }

    @Test
    void symlinkEscapeFromUserHomeIsDenied() {
        assertThrows(CliSecurityException.class, () -> talent.read("~/link/secret.txt", null, null, null, "zh"));
    }

    @Test
    void tildeNamedPathHasNoUserHomeExemption() {
        assertThrows(CliSecurityException.class, () -> talent.read("~x/../../outside/secret.txt", null, null, null, "zh"));
    }

    private static String okContent(ToolResult r) {
        assertFalse(r.isError(), r.getContent());
        return r.getContent();
    }

    private static void assertNoParentSegment(String out) {
        assertFalse(out.contains("../"), out);
    }
}
