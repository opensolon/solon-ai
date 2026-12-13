package org.noear.solon.ai.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.react.ReActAgent;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.react.intercept.HITLInterceptor;
import org.noear.solon.ai.agent.react.intercept.StopLoopInterceptor;
import org.noear.solon.ai.agent.react.intercept.compress.HierarchicalCompressionStrategy;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.chat.CacheControl;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.tool.ToolCall;
import org.noear.solon.ai.harness.agent.TaskTalent;
import org.noear.solon.ai.harness.agent.ToolName;
import org.noear.solon.ai.harness.permission.PermissionBehavior;
import org.noear.solon.ai.harness.permission.PermissionRule;
import org.noear.solon.ai.mcp.client.McpServerParameters;
import org.noear.solon.ai.mount.source.FileMountSource;
import org.noear.solon.ai.mount.Mount;
import org.noear.solon.ai.mount.MountType;

import java.lang.reflect.Field;
import java.net.Proxy;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HarnessEngine.Builder 全量链式配置：每个 builder 方法都必须把值真正写进 options，
 * 且 build() 的校验与扩展初始化时序符合契约。
 */
class HarnessEngineBuilderTest {

    @TempDir
    Path workspace;

    private HarnessEngine.Builder builder() {
        return HarnessEngine.of(workspace.toString(), null)
                .sessionProvider((id, parentId, c) -> InMemoryAgentSession.of(id));
    }

    private static ChatConfig model(String name) {
        ChatConfig c = new ChatConfig();
        c.setName(name);
        c.setModel("m-" + name);
        c.setApiUrl("https://example.invalid/v1");
        c.setApiKey("k");
        return c;
    }

    @Test
    void buildRequiresSessionProvider() {
        // 唯一硬校验：缺 sessionProvider 立即失败（缺模型要到首次 handle 才暴露）
        assertThrows(NullPointerException.class,
                () -> HarnessEngine.of(workspace.toString(), null).build());
    }

    @Test
    void simplePropertiesReachEngine() {
        HarnessEngine e = builder()
                .systemPrompt("sys")
                .userAgent("ua")
                .maxTurns(7)
                .sessionWindowSize(3)
                .compressionThreshold(0.4d)
                .compressionDefaultContextLength(9_000L)
                .cacheControl(new CacheControl())
                .sandboxEnabled(false)
                .sandboxAllowUserHome(false)
                .sandboxSystemRestrict(true)
                .hitlEnabled(true)
                .taskEnabled(false)
                .taskAsyncEnabled(false)
                .bashAsyncEnabled(true)
                .apiRetries(1)
                .mcpRetries(2)
                .modelRetries(3)
                .taskDefaultConcurrency(4)
                .commandPrefix("::")
                .agentPrefix("#")
                .build();

        assertEquals("sys", e.getSystemPrompt());
        assertEquals("ua", e.getUserAgent());
        assertEquals(7, e.getMaxTurns());
        assertEquals(3, e.getSessionWindowSize());
        assertEquals(0.4d, e.getCompressionMaxContextRatio(), 1e-9);
        assertEquals(9_000L, e.getCompressionDefaultContextLength());
        assertNotNull(e.getCacheControl());
        assertFalse(e.isSandboxEnabled());
        assertTrue(e.isSandboxSystemRestrict());
        assertTrue(e.isHitlEnabled());
        assertFalse(e.isTaskEnabled());
        assertFalse(e.isTaskAsyncEnabled());
        // Builder 只写 options，构造函数必须把它推送到执行者
        assertFalse(e.getTaskTalent().isAsyncEnabled());
        // 总开关同样不能只写 options
        assertFalse(e.getTaskTalent().isEnabled());
        assertTrue(e.isBashAsyncEnabled());
        assertEquals(1, e.getApiRetries());
        assertEquals(2, e.getMcpRetries());
        assertEquals(3, e.getModelRetries());
        assertEquals(4, e.getTaskDefaultConcurrency());
        // Builder 只写 options，构造函数必须把它推送到执行者
        assertEquals(4, e.getTaskTalent().getDefaultConcurrency());
        assertEquals("::", e.getCommandPrefix());
        assertEquals("#", e.getAgentPrefix());
    }

    /** 旧 Builder 名（4.2.0 已发布）标弃用但仍须同效，否则下游只升版本不改代码就失效 */
    @Test
    @SuppressWarnings("deprecation")
    void deprecatedBuilderNamesBehaveLikeTaskNames() {
        HarnessEngine e = builder()
                .subagentEnabled(false)
                .subagentDefaultConcurrency(7)
                .build();

        assertFalse(e.isTaskEnabled());
        assertFalse(e.isSubagentEnabled(), "旧名 getter 与新名同效");
        assertFalse(e.getTaskTalent().isEnabled());
        assertEquals(7, e.getTaskDefaultConcurrency());
        assertEquals(7, e.getSubagentDefaultConcurrency(), "旧名 getter 与新名同效");
        assertEquals(7, e.getTaskTalent().getDefaultConcurrency());
    }

    @Test
    void defaultCompressionUsesSingleHierarchicalStrategy() {
        // gitee IKZUUD：默认只用层级滚动摘要（每次压缩一次模型调用）
        HarnessEngine e = builder().build();
        ContextCompressionInterceptor interceptor = e.getCompressionInterceptor();
        assertNotNull(interceptor);
        // 拦截器不为此公开 getter，按字段核对默认装配
        assertTrue(fieldOf(interceptor, "compressionStrategy") instanceof HierarchicalCompressionStrategy);
    }

    private static boolean conversationModeOf(HarnessEngine e) {
        // 策略不为此公开 getter（同 compressionStrategy），按字段核对
        Object strategy = fieldOf(e.getCompressionInterceptor(), "compressionStrategy");
        return (Boolean) fieldOf(strategy, "conversationMode");
    }

    @Test
    void compressionConversationModeReachesDefaultStrategy() {
        // 缺省关闭：摘要请求不带推理请求前缀
        assertFalse(conversationModeOf(builder().build()));

        // 开启后下发到引擎自建的策略，仍是引擎自建的拦截器（跟随运行期的模型重试次数）
        HarnessEngine on = builder().compressionConversationMode(true).build();
        assertTrue(conversationModeOf(on));
        on.setModelRetries(6);
        assertEquals(6, (Integer) fieldOf(on.getCompressionInterceptor(), "maxRetries"));

        // null 不改变缺省值
        assertFalse(conversationModeOf(builder().compressionConversationMode(null).build()));
    }

    @Test
    void compressionDefaultContextLengthReachesDefaultInterceptor() {
        // 模型未配置 contextLength 时按该值计算 Token 阈值；构建时未下发会退回拦截器自身的 128k
        HarnessEngine e = builder().compressionDefaultContextLength(1_000_000L).build();
        assertEquals(1_000_000L, (Long) fieldOf(e.getCompressionInterceptor(), "defaultContextLength"));
        // 未设置时保持原默认值
        assertEquals(128_000L, (Long) fieldOf(builder().build().getCompressionInterceptor(), "defaultContextLength"));
    }

    private static Object fieldOf(Object target, String name) {
        try {
            Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void serviceInterceptorsAndProvidersAreWired() {
        HITLInterceptor hitl = new HITLInterceptor();
        ContextCompressionInterceptor compress = new ContextCompressionInterceptor();
        StopLoopInterceptor stop = new StopLoopInterceptor();

        HarnessEngine e = builder()
                .hitlInterceptor(hitl)
                .compressionInterceptor(compress)
                .stopLoopInterceptor(stop)
                .build();

        assertSame(hitl, e.getHitlInterceptor());
        assertSame(compress, e.getCompressionInterceptor());
        assertSame(stop, e.getStopLoopInterceptor());
        // 自定义的循环拦截器不替用户加排除项
        assertTrue(loopDetected(stop, TaskTalent.TOOL_TASK_WAIT));
    }

    @Test
    void defaultStopLoopInterceptorExcludesTaskWait() {
        StopLoopInterceptor stop = builder().build().getStopLoopInterceptor();

        assertFalse(loopDetected(stop, TaskTalent.TOOL_TASK_WAIT));
        assertTrue(loopDetected(stop, "read"), "其余工具仍受检测");
    }

    /** 同一个无参调用连续三次后，工作记忆里是否出现循环提醒 */
    private static boolean loopDetected(StopLoopInterceptor stop, String toolName) {
        ReActTrace trace = new ReActTrace();
        AssistantMessage call = new AssistantMessage("", "",
                Collections.singletonList(new ToolCall("0", "c", toolName, "{}", Collections.emptyMap())), null);
        for (int i = 0; i < 3; i++) {
            stop.onReasonEnd(trace, null, call, 0L);
            stop.onActionEnd(trace, Collections.emptyList());
        }
        return trace.getWorkingMemory().isEmpty() == false;
    }

    @Test
    void httpProxyBothOverloads() {
        HarnessEngine e = builder().httpProxy("127.0.0.1", 8888).build();
        assertNotNull(e.getHttpProxy());

        Proxy direct = Proxy.NO_PROXY;
        HarnessEngine e2 = builder().httpProxy(direct).build();
        assertSame(direct, e2.getHttpProxy());

        AtomicBoolean hit = new AtomicBoolean();
        HarnessEngine e3 = builder()
                .httpCustomizeAdd(u -> hit.set(true))
                .build();
        e3.getHttpCustomize().accept(null);
        assertTrue(hit.get());

        HarnessEngine e4 = builder().httpCustomizeSet(u -> hit.set(false)).build();
        e4.getHttpCustomize().accept(null);
        assertFalse(hit.get());
    }

    @Test
    void toolWhitelistAndBlacklistThroughBuilder() {
        HarnessEngine e = builder()
                .toolsAdd(ToolName.TOOL_READ, ToolName.TOOL_WRITE)
                .toolsAdd(Collections.singletonList("grep"))
                .disallowedToolsAdd(ToolName.TOOL_BASH)
                .disallowedToolsAdd(Collections.singletonList("edit"))
                .build();

        assertTrue(e.getTools().contains("read"));
        assertTrue(e.getTools().contains("write"));
        assertTrue(e.getTools().contains("grep"));
        assertTrue(e.getDisallowedTools().contains("bash"));
        assertTrue(e.getDisallowedTools().contains("edit"));

        HarnessEngine e2 = builder()
                .toolsAdd(ToolName.TOOL_GLOB)
                .disallowedToolsAdd(ToolName.TOOL_LS)
                .build();
        assertTrue(e2.getTools().contains("glob"));
        assertTrue(e2.getDisallowedTools().contains("ls"));
    }

    @Test
    void modelRegistryThroughBuilder() {
        HarnessEngine e = builder()
                .modelAdd(model("a"))
                .modelAdd(Arrays.asList(model("b"), model("c")))
                .defaultModel("a")
                .build();

        assertEquals(3, e.getModels().size());
        assertEquals("a", e.getDefaultModel());
        assertNotNull(e.getModelOrNull("b"));
    }

    @Test
    void permissionRuleAddAccumulates() {
        HarnessEngine e = builder()
                .permissionRuleAdd(PermissionRule.allow("bash"))
                .permissionRuleAdd(PermissionRule.deny("rm"))
                .build();

        assertEquals(2, e.getPermissionContext().rules().size());
        assertEquals(PermissionBehavior.DENY, e.getPermissionContext().rules().get(1).behavior());
    }

    @Test
    void mountMcpServersAreRegistered() {
        Mount mount = Mount.builder()
                .alias("stuffs")
                .type(MountType.FILES)
                .source(new FileMountSource(workspace))
                .build();

        HarnessEngine e = builder()
                .mountAdd(mount)
                .mcpServerAdd("m1", new McpServerParameters())
                .build();

        assertTrue(e.hasMount("stuffs"));
        assertTrue(e.getMcpServers().containsKey("m1"));
    }

    @Test
    void mountAddRejectsBuiltinAlias() {
        Mount builtin = Mount.builder()
                .alias("@harness-agents")
                .type(MountType.AGENTS)
                .source(new FileMountSource(workspace))
                .build();

        assertThrows(IllegalArgumentException.class, () -> builder().mountAdd(builtin));

        // 【已确认的框架缺陷，用例锁定现状】
        // mountAdd 的 null 守卫只包住了「内置别名」检查，随后的 register(mount) 未防护，
        // 于是 mountAdd(null) 抛 IllegalArgumentException("mount/source must not be null")
        // 而不是被静默忽略。对比 HarnessEngine.addMount(null) 可直接通过。
        assertThrows(IllegalArgumentException.class, () -> builder().mountAdd(null));
    }

    @Test
    void extensionAddInitializesEnabledExtensionDuringBuild() {
        AtomicBoolean initialized = new AtomicBoolean();
        AbsHarnessExtension ext = new AbsHarnessExtension() {
            @Override
            public void onAttach(HarnessEngine engine) {
                initialized.set(true);
            }

            @Override
            public void onAgentBuild(HarnessEngine engine, String agentName, ReActAgent.Builder agentBuilder) {
            }
        };

        HarnessEngine e = builder().extensionAdd(ext).build();
        assertTrue(initialized.get(), "build() 应初始化已启用的扩展");
        assertTrue(e.getExtensions().contains(ext));
    }

    @Test
    void disabledExtensionStillInitializedDuringBuild() {
        // 构建期不看启用状态：initialize 属引擎级装配，开关在子组件与执行时生效
        AtomicBoolean initialized = new AtomicBoolean();
        AbsHarnessExtension ext = new AbsHarnessExtension() {
            @Override
            public boolean isEnabled() {
                return false;
            }

            @Override
            public void onAttach(HarnessEngine engine) {
                initialized.set(true);
            }

            @Override
            public void onAgentBuild(HarnessEngine engine, String agentName, ReActAgent.Builder agentBuilder) {
            }
        };

        builder().extensionAdd(ext).build();
        assertTrue(initialized.get(), "initialize 与启用状态无关");
    }

    @Test
    void commandPrefixRejectsEmptyAtBuildTime() {
        assertThrows(IllegalArgumentException.class, () -> builder().commandPrefix(""));
        assertThrows(IllegalArgumentException.class, () -> builder().agentPrefix(""));
    }
}
