package org.noear.solon.ai.harness.extension.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.react.AbsReActInterceptor;
import org.noear.solon.ai.agent.react.ReActAgent;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.ReActOptionsAmend;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.task.ToolExchanger;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.tool.ToolCall;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.agent.AgentDefinition;
import org.noear.solon.ai.harness.command.BufferedCommandOutput;
import org.noear.solon.ai.harness.command.Command;
import org.noear.solon.ai.harness.command.CommandInput;
import org.noear.solon.ai.harness.command.ParsedCommand;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.mount.Mount;
import org.noear.solon.ai.mount.MountType;
import org.noear.solon.ai.mount.source.InMemoryMountSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 记忆扩展接线：挂载与文件工具、只挂主代理、运行中途索引更新、后台提取调度与守卫、/memory 命令、开关与摘除
 */
class MemoryExtensionTest {

    @TempDir
    Path workspace;

    private InMemoryMountSource workspaceMemory;
    private InMemoryMountSource user;

    private MemoryExtension memory(boolean extract) throws Exception {
        workspaceMemory = new InMemoryMountSource();
        user = new InMemoryMountSource();
        workspaceMemory.writeString("MEMORY.md", "- [a](a.md) — A\n");
        return MemoryExtension.builder()
                .workspaceSource(workspaceMemory)
                .userSource(user)
                .extractEnabled(extract)
                .build();
    }

    private HarnessEngine engine(MemoryExtension memory) {
        return MemoryFixtures.builder(workspace)
                .extensionAdd(memory)
                .toolsAdd(Collections.singletonList("**"))
                .build();
    }

    private static Map<String, Object> path(String p) {
        Map<String, Object> args = new HashMap<>();
        args.put("file_path", p);
        return args;
    }

    private static boolean hasInterceptor(ReActAgent agent, Object interceptor) {
        return agent.getConfig().getDefaultOptions().getInterceptors().stream().anyMatch(r -> r.target == interceptor);
    }

    @Test
    void builderRequiresASource() {
        assertThrows(IllegalStateException.class, () -> MemoryExtension.builder().build());
    }

    @Test
    void fileToolsReadWriteDeleteThroughHiddenMounts() throws Exception {
        HarnessEngine e = engine(memory(false));
        String ws = workspace.toString();

        assertTrue(e.hasMount(MemoryScope.WORKSPACE.getAlias()));
        assertTrue(e.hasMount(MemoryScope.USER.getAlias()));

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
    void onlyMainAgentGetsTalentAndInterceptor() throws Exception {
        MemoryExtension memory = memory(false);
        HarnessEngine e = engine(memory);

        assertTrue(hasInterceptor(e.getMainAgent(), memory.getInterceptor()));

        // 子代理一律不挂：general、写 ** 的、旧定义里显式写 memory 的
        ReActAgent general = e.getAgentBuilder(e.resolveAgent(null, "general")).build();
        assertFalse(hasInterceptor(general, memory.getInterceptor()));
        AgentDefinition all = AgentDefinition.builder().name("all").toolsAdd(Collections.singletonList("**")).build();
        assertFalse(hasInterceptor(e.getAgentBuilder(all).build(), memory.getInterceptor()));
        AgentDefinition legacy = AgentDefinition.builder().name("keeper").toolsAdd(Collections.singletonList("memory")).build();
        assertFalse(hasInterceptor(e.getAgentBuilder(legacy).build(), memory.getInterceptor()));
    }

    @Test
    void freshFallsBackToLastUserMessageWhenAnchorWasCompressed() {
        ChatMessage summary = ChatMessage.ofUser("[压缩摘要] 之前的对话");
        summary.addMetadata("source", "compression");
        ChatMessage oldUser = ChatMessage.ofUser("上一轮 的 用户 发言");
        ChatMessage user = ChatMessage.ofUser("请记住 只用 Java 8");
        ChatMessage rules = ChatMessage.ofUser("项目规范更新");
        rules.addMetadata("source", "project_rules");
        ChatMessage answer = ChatMessage.ofAssistant("好的");
        List<ChatMessage> all = Arrays.asList(summary, oldUser, ChatMessage.ofAssistant("嗯"), user, rules, answer);

        // 锚点还在：从锚点起
        assertEquals(Arrays.asList(user, rules, answer), MemoryInterceptor.freshOf(all, user));
        // 锚点被压缩掉了：从最后一条用户本人的发言起（注入消息不算），不退回取全部
        assertEquals(Arrays.asList(user, rules, answer), MemoryInterceptor.freshOf(all, ChatMessage.ofUser("已被压缩")));
        // 连用户发言都没有：本轮视为没有新消息
        assertTrue(MemoryInterceptor.freshOf(Arrays.asList(summary, answer), null).isEmpty());
    }

    @Test
    void extractionPromptIsMainContextPlusInstruction() throws Exception {
        MemoryExtension memory = memory(true);
        HarnessEngine e = engine(memory);
        try {
            Prompt original = Prompt.of("请记住 这个 项目 只能 用 Java 8");
            ReActTrace trace = MemoryFixtures.trace(original);
            ChatMessage context = trace.getWorkingMemory().getMessages().get(0);
            context.addMetadata("mark", "main");
            trace.getWorkingMemory().addMessage(ChatMessage.ofAssistant("好的"));

            MemoryExtractor.Turn turn = MemoryExtractor.Turn.capture(trace);
            Prompt prompt = new MemoryExtractor(memory, e).promptOf(turn, 99);
            List<ChatMessage> messages = prompt.getMessages();

            assertEquals(3, messages.size(), "本轮上下文 + 一条提取指令");
            assertEquals(context.getContent(), messages.get(0).getContent());
            assertNotSame(context, messages.get(0), "深拷贝：提取运行改元数据不影响主会话");
            assertEquals("main", messages.get(0).getMetadata().get("mark"));
            messages.get(0).addMetadata("mark", "copy");
            assertEquals("main", context.getMetadata().get("mark"));
            assertTrue(messages.get(2).getContent().contains("最近约 2 条"), "N 不超过上下文里的对话条数：" + messages.get(2).getContent());
        } finally {
            e.shutdown();
        }
    }

    @Test
    void turnReplaysRequestConfigWithoutInterceptors() throws Exception {
        ReActTrace trace = MemoryFixtures.trace(Prompt.of("hi"));
        ReActOptions turnOptions = trace.getOptions();
        new ReActOptionsAmend(turnOptions)
                .locale(Locale.ENGLISH)
                .toolContextPut("__cwd", "/w")
                .attrPut("scope", "s")
                .interceptorAdd(new AbsReActInterceptor() {
                });

        ReActOptions replayed = new ReActOptions((ChatModel) null);
        MemoryExtractor.Turn.capture(trace).applyTo(new ReActOptionsAmend(replayed));
        assertEquals(Locale.ENGLISH, replayed.getLocale());
        assertEquals("/w", replayed.getToolContext().get("__cwd"));
        assertEquals("s", replayed.getAttr("scope"));
        assertTrue(replayed.getInterceptors().isEmpty(), "拦截器不复制");
    }

    @Test
    void extractionRunIsIgnoredByInterceptor() throws Exception {
        MemoryExtension memory = memory(true);
        HarnessEngine e = engine(memory);
        try {
            ReActTrace trace = turn(memory, "请记住 这个 项目 只能 用 Java 8", false);
            new ReActOptionsAmend(trace.getOptions()).attrPut(MemoryInterceptor.ATTR_EXTRACTING, Boolean.TRUE);
            memory.getInterceptor().onAgentEnd(trace);
            assertFalse(memory.isExtracting("s1"), "提取运行结束时不再调度自己");
        } finally {
            e.shutdown();
        }
    }

    @Test
    void backgroundChangeIsAnnouncedOnceAndOwnWritesAreNot() throws Exception {
        MemoryExtension memory = memory(false);
        engine(memory);
        MemoryInterceptor interceptor = (MemoryInterceptor) memory.getInterceptor();

        Prompt original = Prompt.of("hi");
        memory.getTalent().getInstruction(original);
        ReActTrace trace = MemoryFixtures.trace(original);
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
    void turnEndSchedulesExtractionOnlyWhenEnabledAndNotWrittenDirectly() throws Exception {
        MemoryExtension off = memory(false);
        engine(off);
        off.getInterceptor().onAgentEnd(turn(off, "请记住 这个 项目 只能 用 Java 8", false));
        assertFalse(off.isExtracting("s1"), "后台提取关闭");

        MemoryExtension on = memory(true);
        HarnessEngine e = engine(on);
        try {
            on.getInterceptor().onAgentEnd(turn(on, "请记住 这个 项目 只能 用 Java 8", true));
            assertFalse(on.isExtracting("s1"), "本轮已直接写过记忆");

            on.getInterceptor().onAgentEnd(turn(on, "请记住 这个 项目 只能 用 Java 8", false));
            assertTrue(on.isExtracting("s1"), "交给后台（假模型不可达：失败后积压保留）");

            e.removeSession("s1");
            assertFalse(on.isExtracting("s1"), "删会话丢弃积压");

            // 运行期关掉：不再调度
            on.setExtractEnabled(false);
            on.getInterceptor().onAgentEnd(turn(on, "请记住 这个 项目 只能 用 Java 8", false));
            assertFalse(on.isExtracting("s1"));
        } finally {
            e.shutdown();
        }
    }

    private static ReActTrace turn(MemoryExtension memory, String userText, boolean writeMemory) throws Exception {
        ReActTrace trace = MemoryFixtures.trace(Prompt.of(userText));
        memory.getInterceptor().onAgentStart(trace);
        if (writeMemory) {
            List<ToolCall> calls = Collections.singletonList(new ToolCall("0", "c1", "write", "{}", path("@workspace-memory/x.md")));
            trace.getWorkingMemory().addMessage(new AssistantMessage("", null, calls, null));
        }
        trace.getWorkingMemory().addMessage(ChatMessage.ofAssistant("好的"));
        return trace;
    }

    @Test
    void extractGuardOnlyAllowsMemoryFileTools() throws Exception {
        MemoryExtension memory = memory(false);
        MemoryExtractGuard guard = new MemoryExtractGuard(new MemoryExtraction(memory.getStore()));
        ReActTrace trace = MemoryFixtures.trace(Prompt.of("hi"));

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
    void aliasInUseFailsFastAndLockedEngineStillMounts() throws Exception {
        // 构建前宿主已有同名挂载：直接报错，不悄悄顶掉
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> MemoryFixtures.builder(workspace)
                .mountAdd(Mount.builder().alias("@workspace-memory").type(MountType.FILES).source(new InMemoryMountSource()).build())
                .extensionAdd(memory(false))
                .build());
        assertTrue(ex.getMessage().contains("@workspace-memory"), ex.getMessage());

        // 运行期不可改的引擎（SERVER）也能在挂接时挂上
        HarnessEngine locked = MemoryFixtures.builder(workspace)
                .runtimeMutable(false)
                .extensionAdd(memory(false))
                .build();
        assertTrue(locked.hasMount("@workspace-memory"));
        assertTrue(locked.hasMount("@user-memory"));

        // 只配了一个作用域时，另一个别名不占用
        HarnessEngine onlyWs = MemoryFixtures.builder(workspace)
                .extensionAdd(MemoryExtension.builder().workspaceSource(new InMemoryMountSource()).build())
                .build();
        assertFalse(onlyWs.hasMount("@user-memory"));
    }

    @Test
    void indexLimitFromBuilder() {
        MemoryExtension memory = MemoryExtension.builder()
                .workspaceSource(new InMemoryMountSource())
                .indexLimit(MemoryScope.WORKSPACE, 10, 3000)
                .build();
        assertEquals(10, memory.getStore().getIndexMaxLines(MemoryScope.WORKSPACE));
        assertEquals(3000, memory.getStore().getIndexMaxChars(MemoryScope.WORKSPACE));
        assertEquals(100, memory.getStore().getIndexMaxLines(MemoryScope.USER), "未设置的用缺省");
    }

    @Test
    void facadeExposesSourcesIndexAndManifest() throws Exception {
        MemoryExtension memory = MemoryExtension.builder().workspaceSource(new InMemoryMountSource()).build();
        assertEquals(Collections.singletonList(MemoryScope.WORKSPACE), memory.getScopes());
        assertNull(memory.getSource(MemoryScope.USER));

        memory.getSource(MemoryScope.WORKSPACE).writeString("x.md", "---\nname: x\ndescription: X\n---\nx\n");
        memory.getSource(MemoryScope.WORKSPACE).writeString(MemoryExtension.INDEX_FILE, "- [x](x.md) — X\n");
        assertEquals(1, memory.scanManifest(MemoryScope.WORKSPACE).size());
        assertTrue(memory.loadIndex(MemoryScope.WORKSPACE).getContent().contains("[x](x.md)"));
    }

    @Test
    void memoryCommandIsRegisteredAndDeclaresATask() throws Exception {
        MemoryExtension memory = memory(false);
        HarnessEngine e = engine(memory);
        Command command = e.getCommandRegistry().get("memory");
        assertNotNull(command);
        assertFalse(command.requiresSession(), "只声明任务意图，不碰会话");

        BufferedCommandOutput out = new BufferedCommandOutput();
        command.execute(e, CommandInput.of(HarnessInput.of(null, "/memory 只看用户目录"),
                ParsedCommand.of("memory", Collections.singletonList("只看用户目录"), "/memory 只看用户目录"), Locale.CHINESE), out);
        String prompt = out.getAgentTaskIntent().getPrompt();
        assertTrue(prompt.contains("`@user-memory/`") && prompt.contains("`@workspace-memory/`"), prompt);
        assertTrue(prompt.endsWith("只看用户目录"), prompt);

        // 不注册
        MemoryExtension silent = MemoryExtension.builder().workspaceSource(new InMemoryMountSource()).command(false).build();
        HarnessEngine e2 = engine(silent);
        assertNull(e2.getCommandRegistry().get("memory"));
    }

    @Test
    void setEnabledTogglesTalentInterceptorAndCommand() throws Exception {
        MemoryExtension memory = memory(false);
        HarnessEngine e = engine(memory);

        memory.setEnabled(false);
        assertFalse(memory.getTalent().isEnabled());
        assertFalse(memory.getInterceptor().isEnabled());
        assertNull(e.getCommandRegistry().find("memory"), "停用的命令不可见");
        assertTrue(e.hasMount("@workspace-memory"), "挂载保留不动");

        memory.setEnabled(true);
        assertTrue(memory.getTalent().isEnabled());
        assertNotNull(e.getCommandRegistry().find("memory"));
    }

    @Test
    void removeExtensionReleasesMountsAndReattachWorks() throws Exception {
        MemoryExtension memory = memory(true);
        HarnessEngine e = engine(memory);
        e.removeExtension(memory);
        assertFalse(e.hasMount("@workspace-memory"));
        assertFalse(e.hasMount("@user-memory"));
        assertFalse(hasInterceptor(e.getMainAgent(), memory.getInterceptor()), "主代理重建后不再带记忆");

        e.addExtension(memory);
        assertTrue(e.hasMount("@workspace-memory"));
        assertTrue(hasInterceptor(e.getMainAgent(), memory.getInterceptor()));
        e.shutdown();
    }
}
