package org.noear.solon.ai.harness.agent;

import features.ai.harness.i18n.HarnessFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.chat.ChatSession;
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
    void groupsAreExpandedWithoutTaskAndNonTools() {
        HarnessEngine engine = HarnessFixtures.engine(workspace);
        List<String> tools = AgentTools.availableOf(engine, def("**"));

        assertTrue(tools.containsAll(Arrays.asList("read", "write", "edit", "bash", "mcp", "generate")), tools.toString());
        assertFalse(tools.contains("task"), "子代理不能再委派");
        assertFalse(tools.contains("code"), "只有指令，没有工具");
        assertFalse(tools.contains("hitl"), "拦截器，不是工具");
        assertFalse(tools.contains("**"));
        assertEquals(engine.getMemoryTalent() != null, tools.contains("memory"), "memory 随记忆提供者");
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
    void generateFollowsSubagentSwitch() {
        HarnessEngine engine = HarnessFixtures.builder(workspace).subagentEnabled(false).build();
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
    void instructionListsToolsForGlobalAndSessionAgents() {
        HarnessEngine engine = HarnessFixtures.engine(workspace);
        AgentSession s1 = engine.getSession("s1");
        engine.getGenerateTalent().generate("helper", "helper desc", "sp", Arrays.asList("read", "grep"), null,
                false, null, "s1", null);
        engine.getGenerateTalent().generate("bare", "bare desc", "sp", null, null, false, null, "s1", null);

        Prompt prompt = Prompt.of("hi");
        prompt.attrs().put(ChatSession.ATTR_SESSIONID, s1.getSessionId());
        String instruction = engine.getTaskTalent().getInstruction(prompt);

        assertTrue(instruction.contains("  - \"bash\": Bash 命令执行专家，负责 git 操作、构建、测试等命令行与终端任务 〔可用工具：ls, read, bash〕"),
                instruction);
        assertTrue(instruction.contains("  - \"helper\": helper desc 〔可用工具：read, grep〕"), instruction);
        assertTrue(instruction.contains("  - \"bare\": bare desc 〔可用工具：无〕"), instruction);
    }
}
