package org.noear.solon.ai.harness.agent;

import org.noear.solon.ai.mount.source.InMemoryMountSource;
import features.ai.harness.i18n.HarnessFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.harness.HarnessEngine;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 子代理清单里的可用工具：与 AgentFactory 装配同口径，主代理不必读定义文件就能判断能否委派。
 */
class AgentToolsTest {
    @TempDir
    Path workspace;

    private static AgentDefinition def(String... tools) {
        return AgentDefinition.builder().name("a").description("d").toolsAdd(Arrays.asList(tools)).build();
    }

    @Test
    void declaredOrderIsKeptAndSynonymsAreNormalized() {
        HarnessEngine engine = HarnessFixtures.engine(workspace);
        assertEquals(Arrays.asList("ls", "read", "bash", "openapi"),
                AgentTools.availableOf(engine, def("list", "read", "bash", "ls", "restapi")));
    }

    @Test
    void editBringsReadAndWrite() {
        HarnessEngine engine = HarnessFixtures.engine(workspace);
        assertEquals(Arrays.asList("edit", "read", "write"), AgentTools.availableOf(engine, def("edit")));
    }

    @Test
    void memoryBringsFileToolsOnlyWhenEnabled() {
        assertEquals(Collections.emptyList(), AgentTools.availableOf(HarnessFixtures.engine(workspace), def("memory")));

        HarnessEngine withMemory = HarnessFixtures.builder(workspace)
                .memoryWorkspaceSource(new InMemoryMountSource())
                .build();
        assertEquals(Arrays.asList("edit", "read", "write", "rm"), AgentTools.availableOf(withMemory, def("memory")));
    }

    @Test
    void groupsAreExpandedWithoutTaskAndNonTools() {
        HarnessEngine engine = HarnessFixtures.engine(workspace);
        List<String> tools = AgentTools.availableOf(engine, def("**"));

        assertTrue(tools.containsAll(Arrays.asList("read", "write", "edit", "bash", "mcp")), tools.toString());
        assertFalse(tools.contains("task"), "子代理不能再委派");
        assertFalse(tools.contains("generate"), "generate 已移除");
        assertFalse(tools.contains("code"), "只有指令，没有工具");
        assertFalse(tools.contains("hitl"), "拦截器，不是工具");
        assertFalse(tools.contains("**"));
        assertFalse(tools.contains("memory"), "记忆没有专用工具");
        assertTrue(tools.contains("rm"), tools.toString());
    }

    @Test
    void disallowedAndUnknownAreDropped() {
        HarnessEngine engine = HarnessFixtures.builder(workspace)
                .disallowedToolsAdd(Collections.singletonList("bash"))
                .build();
        AgentDefinition d = def("read", "bash", "write", "no_such_tool");
        d.getMetadata().getDisallowedTools().add("write");

        assertEquals(Collections.singletonList("read"), AgentTools.availableOf(engine, d));
    }

    @Test
    void removedGenerateIsNotListed() {
        HarnessEngine engine = HarnessFixtures.engine(workspace);
        assertEquals(Collections.singletonList("read"), AgentTools.availableOf(engine, def("read", "generate")));
    }

    @Test
    void noToolsIsEmpty() {
        HarnessEngine engine = HarnessFixtures.engine(workspace);
        AgentDefinition d = def();
        d.getMetadata().setTools(null);
        assertTrue(AgentTools.availableOf(engine, d).isEmpty());
    }

    @Test
    void instructionListsToolsForEachAgent() {
        HarnessEngine engine = HarnessFixtures.engine(workspace);
        engine.getAgentManager().addAgent(AgentDefinition.builder().name("helper").description("helper desc")
                .toolsAdd("read", "grep").build());
        AgentDefinition bare = AgentDefinition.builder().name("bare").description("bare desc").build();
        bare.getMetadata().setTools(null);
        engine.getAgentManager().addAgent(bare);

        String instruction = engine.getTaskTalent().getInstruction(Prompt.of("hi"));

        assertTrue(instruction.contains("  - \"bash\": Bash 命令执行专家，负责 git 操作、构建、测试等命令行与终端任务 〔可用工具：ls, read, bash〕"),
                instruction);
        assertTrue(instruction.contains("  - \"helper\": helper desc 〔可用工具：read, grep〕"), instruction);
        assertTrue(instruction.contains("  - \"bare\": bare desc 〔可用工具：无〕"), instruction);
    }
}
