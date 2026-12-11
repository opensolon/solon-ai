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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.mount.MountManager;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 重复添加的工具只保留一份（如 edit 连带再加 read / write），顺序按首次加入
 */
class TerminalTalentProxyTest {
    @TempDir
    Path ws;

    @Test
    void addToolsDeduplicatesByName() {
        TerminalTalentProxy proxy = new TerminalTalentProxy(new TerminalTalent(new MountManager(ws.toString())));
        proxy.addTools("read", "write");
        proxy.addTools("edit", "read", "write");

        List<String> names = proxy.getTools(null).stream().map(FunctionTool::name).collect(Collectors.toList());
        assertEquals(Arrays.asList("read", "write", "edit"), names);
    }
}
