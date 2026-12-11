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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 沙盒允许访问用户目录时，ls / glob / grep 对 ~ 路径要能列出内容（不能因按工作区判越界而静默为空），
 * 用户目录下的强制保护文件仍然不可见。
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
        ToolResult r = talent.ls("~/docs", null, true, null, "zh");
        assertFalse(r.isError(), r.getContent());
        assertTrue(r.getContent().contains("a.txt"), r.getContent());
        assertFalse(r.getContent().contains(".bashrc"), r.getContent());
    }

    @Test
    void globFindsInUserHomeDir() throws Exception {
        ToolResult r = talent.glob("*.txt", "~/docs", null, "zh");
        assertFalse(r.isError(), r.getContent());
        assertTrue(r.getContent().contains("a.txt"), r.getContent());
    }

    @Test
    void grepSearchesUserHomeDir() throws Exception {
        ToolResult r = talent.grep("alpha", "~/docs", null, null, "zh");
        assertFalse(r.isError(), r.getContent());
        assertTrue(r.getContent().contains("a.txt"), r.getContent());
        assertFalse(r.getContent().contains(".bashrc"), r.getContent());
    }
}
