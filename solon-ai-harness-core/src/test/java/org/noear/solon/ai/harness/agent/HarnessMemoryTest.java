package org.noear.solon.ai.harness.agent;

import features.ai.harness.i18n.HarnessFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.react.ReActAgent;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.task.ToolExchanger;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.tool.ToolCall;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.mount.source.InMemoryMountSource;
import org.noear.solon.ai.mount.Mount;
import org.noear.solon.ai.mount.MountType;
import org.noear.solon.ai.talents.memory.MemoryScope;
import org.noear.solon.ai.talents.memory.extract.MemoryExtraction;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 引擎记忆接线：挂载与文件工具、代理装配、运行中途索引更新、后台提取调度与守卫
 */
class HarnessMemoryTest {

    @TempDir
    Path workspace;

    private InMemoryMountSource workspaceMemory;
    private InMemoryMountSource user;

    private HarnessEngine engine(boolean extract) throws Exception {
        workspaceMemory = new InMemoryMountSource();
        user = new InMemoryMountSource();
        workspaceMemory.writeString("MEMORY.md", "- [a](a.md) — A\n");
        return HarnessFixtures.builder(workspace)
                .memoryWorkspaceSource(workspaceMemory)
                .memoryUserSource(user)
                .memoryExtractEnabled(extract)
                .toolsAdd(Collections.singletonList("**"))
                .build();
    }

    private static Map<String, Object> path(String p) {
        Map<String, Object> args = new HashMap<>();
        args.put("file_path", p);
        return args;
    }

    @Test
    void noSourcesNoMemory() {
        HarnessEngine e = HarnessFixtures.engine(workspace);
        assertNull(e.getMemory());
        assertNull(e.getMemoryTalent());
    }

    @Test
    void fileToolsReadWriteDeleteThroughHiddenMounts() throws Exception {
        HarnessEngine e = engine(false);
        String ws = workspace.toString();

        assertFalse(e.getTerminalTalent().write("@workspace-memory/b.md", "---\nname: b\n---\nB\n", ws, null).isError());
        assertNotNull(workspaceMemory.stat("b.md"));
        assertFalse(e.getTerminalTalent().write("@user-memory/u.md", "U", ws, null).isError());
        assertNotNull(user.stat("u.md"));
        assertFalse(e.getTerminalTalent().rm("@workspace-memory/b.md", null, ws, null).isError());
        assertNull(workspaceMemory.stat("b.md"));

        // 隐藏挂载：终端指令的挂载清单里没有
        String instruction = e.getTerminalTalent().getInstruction(Prompt.of("hi"));
        assertFalse(instruction.contains("@workspace-memory"), instruction);
        assertFalse(instruction.contains("@user-memory"), instruction);
    }

    @Test
    void agentsGetTalentInterceptorAndFileTools() throws Exception {
        HarnessEngine e = engine(false);
        HarnessMemory memory = e.getMemory();

        ReActAgent main = e.getMainAgent();
        assertTrue(hasInterceptor(main, memory.getInterceptor(true)));
        assertFalse(hasInterceptor(main, memory.getInterceptor(false)));

        // 记忆只挂主代理：general 不声明，自定义子代理写 ** 也不带；显式写 memory 的才挂
        ReActAgent general = e.getAgentBuilder(e.resolveAgent(null, "general")).build();
        assertFalse(hasInterceptor(general, memory.getInterceptor(false)));

        AgentDefinition all = AgentDefinition.builder().name("all").toolsAdd(Collections.singletonList("**")).build();
        assertFalse(hasInterceptor(e.getAgentBuilder(all).build(), memory.getInterceptor(false)));

        AgentDefinition explicit = AgentDefinition.builder().name("keeper").toolsAdd(Collections.singletonList("memory")).build();
        assertTrue(hasInterceptor(e.getAgentBuilder(explicit).build(), memory.getInterceptor(false)));
        assertEquals(Arrays.asList("edit", "read", "write", "rm"), AgentTools.availableOf(e, explicit));

        AgentDefinition extract = e.resolveAgent(null, HarnessMemory.EXTRACT_AGENT);
        assertNotNull(extract);
        assertTrue(extract.isHidden());
        assertEquals(Arrays.asList("read", "glob", "grep", "ls", "edit", "write", "rm"),
                AgentTools.availableOf(e, extract));
    }

    private static boolean hasInterceptor(ReActAgent agent, Object interceptor) {
        return agent.getConfig().getDefaultOptions().getInterceptors().stream().anyMatch(r -> r.target == interceptor);
    }

    private static ReActTrace trace(Prompt original) throws Exception {
        ReActTrace trace = HarnessFixtures.trace(null, false);
        HarnessFixtures.set(trace, "originalPrompt", original);
        HarnessFixtures.set(trace, "workingMemory", Prompt.of(new ArrayList<>(original.getMessages())));
        HarnessFixtures.set(trace, "session", InMemoryAgentSession.of("s1"));
        return trace;
    }

    @Test
    void backgroundChangeIsAnnouncedOnceAndOwnWritesAreNot() throws Exception {
        HarnessEngine e = engine(false);
        HarnessMemory memory = e.getMemory();
        MemoryInterceptor interceptor = (MemoryInterceptor) memory.getInterceptor(true);

        Prompt original = Prompt.of("hi");
        memory.getTalent().getInstruction(original);
        ReActTrace trace = trace(original);
        interceptor.onAgentStart(trace);

        int base = trace.getWorkingMemory().getMessages().size();
        interceptor.onReasonStart(trace, new StringBuilder());
        assertEquals(base, trace.getWorkingMemory().getMessages().size(), "没有后台变化");

        // 后台改了索引
        workspaceMemory.writeString("MEMORY.md", "- [a](a.md) — A\n- [c](c.md) — C\n");
        memory.notifyChanged();
        interceptor.onReasonStart(trace, new StringBuilder());
        List<ChatMessage> messages = trace.getWorkingMemory().getMessages();
        assertEquals(base + 1, messages.size());
        ChatMessage update = messages.get(messages.size() - 1);
        assertEquals(MemoryInterceptor.MESSAGE_SOURCE, update.getMetadata().get("source"));
        assertTrue(update.getContent().contains("- [c](c.md) — C"), update.getContent());

        interceptor.onReasonStart(trace, new StringBuilder());
        assertEquals(base + 1, trace.getWorkingMemory().getMessages().size(), "只通知一次");

        // 自己写的：静默同步
        workspaceMemory.writeString("MEMORY.md", "- [a](a.md) — A\n- [c](c.md) — C\n- [d](d.md) — D\n");
        ToolExchanger write = new ToolExchanger("c1", "edit", path("@workspace-memory/MEMORY.md"));
        write.setToolResult(ToolResult.success("ok"));
        interceptor.onActionEnd(trace, Collections.singletonList(write));
        memory.notifyChanged();
        interceptor.onReasonStart(trace, new StringBuilder());
        assertEquals(base + 1, trace.getWorkingMemory().getMessages().size(), "自己写的不通知");
    }

    @Test
    void turnEndSchedulesExtractionOnlyWhenEnabledForMainAndNotWrittenDirectly() throws Exception {
        HarnessEngine off = engine(false);
        ReActTrace t1 = turn(off, "请记住 这个 项目 只能 用 Java 8", false);
        off.getMemory().getInterceptor(true).onAgentEnd(t1);
        assertFalse(off.getMemory().isExtracting("s1"), "后台提取关闭");

        HarnessEngine on = engine(true);
        try {
            ReActTrace sub = turn(on, "请记住 这个 项目 只能 用 Java 8", false);
            on.getMemory().getInterceptor(false).onAgentEnd(sub);
            assertFalse(on.getMemory().isExtracting("s1"), "子代理不调度");

            ReActTrace wrote = turn(on, "请记住 这个 项目 只能 用 Java 8", true);
            on.getMemory().getInterceptor(true).onAgentEnd(wrote);
            assertFalse(on.getMemory().isExtracting("s1"), "本轮已直接写过记忆");

            ReActTrace t2 = turn(on, "请记住 这个 项目 只能 用 Java 8", false);
            on.getMemory().getInterceptor(true).onAgentEnd(t2);
            assertTrue(on.getMemory().isExtracting("s1"), "交给后台（假模型不可达：失败后积压保留）");

            on.removeSession("s1");
            assertFalse(on.getMemory().isExtracting("s1"), "删会话丢弃积压");
        } finally {
            on.shutdown();
        }
    }

    private static ReActTrace turn(HarnessEngine e, String userText, boolean writeMemory) throws Exception {
        Prompt original = Prompt.of(userText);
        ReActTrace trace = trace(original);
        MemoryInterceptor main = (MemoryInterceptor) e.getMemory().getInterceptor(true);
        main.onAgentStart(trace);
        if (writeMemory) {
            List<ToolCall> calls = Collections.singletonList(new ToolCall("0", "c1", "write", "{}", path("@workspace-memory/x.md")));
            trace.getWorkingMemory().addMessage(new AssistantMessage("", null, calls, null));
        }
        trace.getWorkingMemory().addMessage(ChatMessage.ofAssistant("好的"));
        return trace;
    }

    @Test
    void extractGuardOnlyAllowsMemoryFileTools() throws Exception {
        HarnessEngine e = engine(false);
        MemoryExtractGuard guard = new MemoryExtractGuard(new MemoryExtraction(e.getMemoryTalent().getStore()));
        ReActTrace trace = HarnessFixtures.trace(null, false);

        ToolExchanger ok = new ToolExchanger("c1", "write", path("@workspace-memory/a.md"));
        guard.onToolCallStart(trace, ok);
        assertNull(ok.getToolResult());

        ToolExchanger outside = new ToolExchanger("c2", "write", path("src/A.java"));
        guard.onToolCallStart(trace, outside);
        assertTrue(outside.getToolResult().isError());

        Map<String, Object> cmd = new HashMap<>();
        cmd.put("command", "rm -rf /");
        ToolExchanger bash = new ToolExchanger("c3", "bash", cmd);
        guard.onActionStart(trace, Collections.singletonList(bash));
        assertTrue(bash.getToolResult().isError());

        assertTrue(MemoryInterceptor.isMemoryWrite("rm", path("@user-memory/a.md")));
        assertFalse(MemoryInterceptor.isMemoryWrite("read", path("@workspace-memory/a.md")));
        assertFalse(MemoryInterceptor.isMemoryWrite("write", path("memory/a.md")));
    }

    @Test
    void memoryAliasesAreReserved() throws Exception {
        // 构建前已有同名挂载：直接报错，不悄悄顶掉
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> HarnessFixtures.builder(workspace)
                .mountAdd(Mount.builder().alias("@workspace-memory").type(MountType.FILES).source(new InMemoryMountSource()).build())
                .memoryWorkspaceSource(new InMemoryMountSource())
                .build());
        assertTrue(ex.getMessage().contains("@workspace-memory"), ex.getMessage());

        // 构建后不可替换、不可移除
        HarnessEngine e = engine(false);
        Mount other = Mount.builder().alias("@user-memory").type(MountType.FILES).source(new InMemoryMountSource()).build();
        assertThrows(IllegalArgumentException.class, () -> e.addMount(other));
        assertThrows(IllegalArgumentException.class, () -> e.removeMount("workspace-memory"));

        // 只配了一个作用域时，另一个别名不保留
        HarnessEngine onlyWs = HarnessFixtures.builder(workspace).memoryWorkspaceSource(new InMemoryMountSource()).build();
        onlyWs.addMount(other);
        assertNotNull(onlyWs.getMount("@user-memory"));
    }

    @Test
    void indexLimitFromBuilder() throws Exception {
        HarnessEngine e = HarnessFixtures.builder(workspace)
                .memoryWorkspaceSource(new InMemoryMountSource())
                .memoryIndexLimit(MemoryScope.WORKSPACE, 10, 3000)
                .build();
        assertEquals(10, e.getMemoryTalent().getStore().getIndexMaxLines(MemoryScope.WORKSPACE));
        assertEquals(3000, e.getMemoryTalent().getStore().getIndexMaxChars(MemoryScope.WORKSPACE));
        assertEquals(100, e.getMemoryTalent().getStore().getIndexMaxLines(MemoryScope.USER), "未设置的用缺省");
    }
}
