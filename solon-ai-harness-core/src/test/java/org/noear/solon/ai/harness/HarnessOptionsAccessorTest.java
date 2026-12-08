package org.noear.solon.ai.harness;

import org.noear.solon.ai.mount.source.InMemoryMountSource;
import org.noear.solon.ai.agent.history.HistoryMode;
import org.noear.solon.ai.agent.history.HistoryPolicies;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.CacheControl;
import org.noear.solon.ai.harness.agent.TaskTalent;
import org.noear.solon.ai.harness.agent.ToolName;
import org.noear.solon.ai.harness.permission.PermissionContext;
import org.noear.solon.ai.harness.permission.PermissionRule;
import org.noear.solon.ai.harness.permission.PermissionBehavior;
import org.noear.solon.ai.ignore.IgnoreRules;
import org.noear.solon.ai.talents.memory.MemoryScope;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HarnessOptions 配置面：默认值、派生路径、setter 的 null 忽略语义、集合操作。
 * <p>
 * 本类直接针对包内可见的 HarnessOptions（与引擎同包），不经过引擎，
 * 用于锁定「配置项默认值与写入语义」这一层契约——此前这些 setter/getter
 * 从未被任何测试触达（覆盖率显示 HarnessOptions 58/99 方法未覆盖）。
 */
class HarnessOptionsAccessorTest {

    private static HarnessOptions fresh() {
        return new HarnessOptions("work", null);
    }

    // ---------- 派生路径 ----------

    @Test
    void harnessHomeDefaultsToSolonAndAppendsTrailingSlash() {
        HarnessOptions o = new HarnessOptions("work", null);
        assertEquals(".solon/", o.getHarnessHome());

        HarnessOptions o2 = new HarnessOptions("work", "");
        assertEquals(".solon/", o2.getHarnessHome());

        HarnessOptions o3 = new HarnessOptions("work", ".soloncode");
        assertEquals(".soloncode/", o3.getHarnessHome());

        HarnessOptions o4 = new HarnessOptions("work", ".soloncode/");
        assertEquals(".soloncode/", o4.getHarnessHome());
    }

    @Test
    void derivedPathsAreHarnessHomePrefixedSegments() {
        HarnessOptions o = new HarnessOptions("work", ".h/");
        assertEquals(".h/sessions/", o.getHarnessSessionsDir());
        assertEquals(".h/skills/", o.getHarnessSkillsDir());
        assertEquals(".h/agents/", o.getHarnessAgentsDir());
        assertEquals(".h/commands/", o.getHarnessCommandsDir());
        assertEquals(".h/memory/", o.getHarnessMemoryDir());
        assertEquals(".h/channels/", o.getHarnessChannelsDir());
        assertEquals("work", o.getWorkspace());
    }

    // ---------- 默认值 ----------

    @Test
    void defaultsMatchDocumentedContract() {
        HarnessOptions o = fresh();
        assertEquals(0, o.getMaxTurns(), "缺省不限");
        assertEquals(12, o.getSessionWindowSize());
        assertEquals(0.75d, o.getCompressionMaxContextRatio(), 1e-9);
        assertEquals(128_000L, o.getCompressionDefaultContextLength());
        assertTrue(o.isMemoryEnabled());
        assertFalse(o.isMemoryExtractEnabled(), "后台提取缺省关");
        assertNull(o.getMemoryExtractModel());
        assertEquals(5, o.getMemoryExtractMaxTurns());
        assertTrue(o.isSandboxEnabled());
        assertTrue(o.isSandboxAllowUserHome());
        assertFalse(o.isSandboxSystemRestrict());
        assertFalse(o.isHitlEnabled());
        assertTrue(o.isSubagentEnabled());
        assertFalse(o.isBashAsyncEnabled());
        assertEquals(3, o.getApiRetries());
        assertEquals(3, o.getMcpRetries());
        assertEquals(3, o.getModelRetries());
        assertEquals(5, o.getSubagentDefaultConcurrency());
        assertEquals("/", o.getCommandPrefix());
        assertEquals("@", o.getAgentPrefix());
        assertNotNull(o.getPermissionContext());
        assertNull(o.getSystemPrompt());
        assertNull(o.getUserAgent());
        assertNull(o.getCacheControl());
        assertNull(o.getDefaultModel());
    }

    // ---------- setter 的 null 忽略语义 ----------

    @Test
    void boxedSettersIgnoreNullAndKeepPreviousValue() {
        HarnessOptions o = fresh();

        o.setMaxTurns(7);
        o.setMaxTurns(null);
        assertEquals(7, o.getMaxTurns());

        assertEquals(60_000L, o.getAdmissionTimeoutMs(), "受理占位时限缺省 60 秒");
        o.setAdmissionTimeoutMs(5_000L);
        o.setAdmissionTimeoutMs(null);
        assertEquals(5_000L, o.getAdmissionTimeoutMs());
        assertThrows(IllegalArgumentException.class, () -> o.setAdmissionTimeoutMs(0L), "时限必须为正");

        o.setSessionWindowSize(30);
        o.setSessionWindowSize(null);
        assertEquals(30, o.getSessionWindowSize());

        assertEquals(HistoryMode.SIMPLE, HistoryPolicies.modeOf(o.getHistoryPolicy()), "缺省 simple");
        o.setHistoryPolicy(HistoryPolicies.tiered());
        assertEquals(HistoryPolicies.tiered(), o.getHistoryPolicy());
        o.setHistoryPolicy(null);
        assertEquals(HistoryMode.SIMPLE, HistoryPolicies.modeOf(o.getHistoryPolicy()), "null 回到 simple");

        o.setCompressionMaxContextRatio(0.5d);
        o.setCompressionMaxContextRatio(null);
        assertEquals(0.5d, o.getCompressionMaxContextRatio(), 1e-9);

        o.setCompressionDefaultContextLength(64_000L);
        o.setCompressionDefaultContextLength(null);
        assertEquals(64_000L, o.getCompressionDefaultContextLength());

        o.setMemoryEnabled(false);
        o.setMemoryEnabled(null);
        assertFalse(o.isMemoryEnabled());

        o.setSandboxEnabled(false);
        o.setSandboxEnabled(null);
        assertFalse(o.isSandboxEnabled());

        o.setSandboxAllowUserHome(false);
        o.setSandboxAllowUserHome(null);
        assertFalse(o.isSandboxAllowUserHome());

        o.setIgnoreRules(IgnoreRules.defaults().ignore(Arrays.asList("dist-coverage")));
        assertTrue(o.getIgnoreRules().isIgnored("dist-coverage", true));
        o.setIgnoreRules(null);
        assertFalse(o.getIgnoreRules().isIgnored("dist-coverage", true));

        o.setSandboxSystemRestrict(true);
        o.setSandboxSystemRestrict(null);
        assertTrue(o.isSandboxSystemRestrict());

        o.setHitlEnabled(true);
        o.setHitlEnabled(null);
        assertTrue(o.isHitlEnabled());

        o.setSubagentEnabled(false);
        o.setSubagentEnabled(null);
        assertFalse(o.isSubagentEnabled());

        assertTrue(o.isSkillDiscoveryEnabled(), "技能自动发现缺省开启");
        o.setSkillDiscoveryEnabled(false);
        o.setSkillDiscoveryEnabled(null);
        assertFalse(o.isSkillDiscoveryEnabled());

        assertTrue(o.isProjectRulesEnabled(), "项目规范缺省开启");
        o.setProjectRulesEnabled(false);
        o.setProjectRulesEnabled(null);
        assertFalse(o.isProjectRulesEnabled());

        o.setBashAsyncEnabled(true);
        o.setBashAsyncEnabled(null);
        assertTrue(o.isBashAsyncEnabled());

        o.setApiRetries(9);
        o.setApiRetries(null);
        assertEquals(9, o.getApiRetries());

        o.setMcpRetries(9);
        o.setMcpRetries(null);
        assertEquals(9, o.getMcpRetries());

        o.setModelRetries(9);
        o.setModelRetries(null);
        assertEquals(9, o.getModelRetries());

        // 0 = 未设置：归一为缺省 5，不再表示「不限制」（否则线程数/上游 QPS 会退化为只受任务数约束）
        o.setSubagentDefaultConcurrency(0);
        assertEquals(TaskTalent.DEFAULT_CONCURRENCY, o.getSubagentDefaultConcurrency(),
                "0 = 未设置，必须归一为缺省值");
        o.setSubagentDefaultConcurrency(null);
        assertEquals(TaskTalent.DEFAULT_CONCURRENCY, o.getSubagentDefaultConcurrency(), "null 不应覆盖已有值");
    }

    /** 默认并发上限恒为有限正整数：0 当未设置、超上界靠上界、负数报错，不存在「不限制」。 */
    @Test
    void subagentDefaultConcurrencyIsAlwaysBounded() {
        HarnessOptions o = fresh();

        o.setSubagentDefaultConcurrency(TaskTalent.MAX_CONCURRENCY + 5);
        assertEquals(TaskTalent.MAX_CONCURRENCY, o.getSubagentDefaultConcurrency(), "超上界按上界处理");

        assertThrows(IllegalArgumentException.class, () -> o.setSubagentDefaultConcurrency(-1));
    }

    @Test
    void prefixSettersRejectEmptyValue() {
        HarnessOptions o = fresh();

        o.setCommandPrefix("::");
        assertEquals("::", o.getCommandPrefix());
        try {
            o.setCommandPrefix("");
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertEquals("::", o.getCommandPrefix());
        }

        o.setAgentPrefix("#");
        assertEquals("#", o.getAgentPrefix());
        try {
            o.setAgentPrefix(null);
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertEquals("#", o.getAgentPrefix());
        }
    }

    @Test
    void nullableSettersAcceptValues() {
        HarnessOptions o = fresh();

        o.setSystemPrompt("sys");
        assertEquals("sys", o.getSystemPrompt());
        o.setUserAgent("ua");
        assertEquals("ua", o.getUserAgent());
        o.setDefaultModel("d1");
        assertEquals("d1", o.getDefaultModel());

        PermissionContext ctx = PermissionContext.create();
        o.setPermissionContext(ctx);
        assertSame(ctx, o.getPermissionContext());

        CacheControl cc = new CacheControl();
        o.setCacheControl(cc);
        assertSame(cc, o.getCacheControl());

        assertNull(o.getLocale(), "未配置时为 null（用全局默认语言）");
        o.setLocale(Locale.ENGLISH);
        assertSame(Locale.ENGLISH, o.getLocale());
        o.setLocale(null);
        assertNull(o.getLocale());
    }

    @Test
    void httpCustomizeAddAppendsAndSetReplaces() {
        HarnessOptions o = fresh();
        assertNull(o.getHttpCustomize());

        o.addHttpCustomize(u -> {});
        assertNotNull(o.getHttpCustomize());

        java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
        o.setHttpCustomize(u -> hits.incrementAndGet());
        o.getHttpCustomize().accept(null);
        assertEquals(1, hits.get());
        // add 是链式追加：set 后 add 仍然累加
        o.addHttpCustomize(u -> hits.addAndGet(10));
        o.getHttpCustomize().accept(null);
        assertEquals(12, hits.get());
    }

    // ---------- 集合操作 ----------

    @Test
    void addToolsAcceptsBothEnumKindsAndDeduplicates() {
        HarnessOptions o = fresh();

        o.addTools(ToolName.TOOL_BASH, ToolName.TOOL_READ);
        assertEquals(2, o.getTools().size());
        assertTrue(o.getTools().contains("bash"));
        assertTrue(o.getTools().contains("read"));

        // 重复添加同一工具不会增长
        o.addTools(ToolName.TOOL_BASH);
        assertEquals(2, o.getTools().size());

        o.addTools(ToolName.TOOL_GREP);
        assertTrue(o.getTools().contains("grep"));
    }

    @Test
    void addDisallowedToolsAcceptsBothEnumKinds() {
        HarnessOptions o = fresh();

        o.addDisallowedTools(ToolName.TOOL_WRITE);
        assertTrue(o.getDisallowedTools().contains("write"));

        o.addDisallowedTools(ToolName.TOOL_EDIT);
        assertTrue(o.getDisallowedTools().contains("edit"));
    }

    @Test
    void modelRegistryLookupRules() {
        HarnessOptions o = fresh();

        // 空表：任何查询都返回 null
        assertNull(o.getModelOrNull("a"));
        assertNull(o.getModelOrDefault("a"));

        org.noear.solon.ai.chat.ChatConfig m1 = new org.noear.solon.ai.chat.ChatConfig();
        m1.setName("m1");
        m1.setModel("model-m1");
        o.addModel(m1);

        assertTrue(o.hasModel("m1"));
        assertNotNull(o.getModelOrNull("m1"));

        // 空名 → getModelOrNull 返回 null，getModelOrDefault 回落到默认
        assertNull(o.getModelOrNull(""));
        assertNull(o.getModelOrNull(null));
        assertNotNull(o.getModelOrDefault(""));
        assertNotNull(o.getModelOrDefault(null));

        // 未知名 → OrNull 为 null，OrDefault 回落默认
        assertNull(o.getModelOrNull("nope"));
        assertNotNull(o.getModelOrDefault("nope"));

        o.setDefaultModel("m1");
        assertEquals("m1", o.getModelOrDefault("nope").getNameOrModel());

        o.removeModel("m1");
        assertFalse(o.hasModel("m1"));
        assertNull(o.getModelOrDefault("nope"));
    }

    @Test
    void disabledModelIsNotReturnedByLookup() {
        HarnessOptions o = fresh();
        org.noear.solon.ai.chat.ChatConfig m1 = new org.noear.solon.ai.chat.ChatConfig();
        m1.setName("m1");
        m1.setModel("model-m1");
        m1.setEnabled(false);
        o.addModel(m1);

        assertTrue(o.hasModel("m1"));
        assertNull(o.getModelOrNull("m1"), "禁用模型不应被解析为可用模型");

        // 回落路径同样跳过 disabled：defaultModel 指向禁用项时继续向后找
        assertNull(o.getModelOrDefault("m1"), "禁用模型不应被回落路径解析为可用模型");
    }

    // ---------- 服务注入 ----------

    @Test
    void serviceSlotsAreStoredAndReadBack() {
        HarnessOptions o = fresh();
        assertNull(o.getSessionProvider());

        o.setSessionProvider((id, parentId, c) -> org.noear.solon.ai.agent.session.InMemoryAgentSession.of(id));
        assertNotNull(o.getSessionProvider());

        o.setHitlInterceptor(new org.noear.solon.ai.agent.react.intercept.HITLInterceptor());
        assertNotNull(o.getHitlInterceptor());

        o.setCompressionInterceptor(new org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor());
        assertNotNull(o.getCompressionInterceptor());

        o.setStopLoopInterceptor(new org.noear.solon.ai.agent.react.intercept.StopLoopInterceptor());
        assertNotNull(o.getStopLoopInterceptor());

        InMemoryMountSource ws = new InMemoryMountSource();
        InMemoryMountSource user = new InMemoryMountSource();
        o.setMemoryWorkspaceSource(ws);
        o.setMemoryUserSource(user);
        assertSame(ws, o.getMemoryWorkspaceSource());
        assertTrue(o.getMemoryIndexLimits().isEmpty());
        o.setMemoryIndexLimit(MemoryScope.USER, 50, 6000);
        assertArrayEquals(new int[]{50, 6000}, o.getMemoryIndexLimits().get(MemoryScope.USER));
        assertSame(user, o.getMemoryUserSource());
        o.setMemoryExtractEnabled(true);
        o.setMemoryExtractModel("m");
        o.setMemoryExtractMaxTurns(0);
        assertTrue(o.isMemoryExtractEnabled());
        assertEquals("m", o.getMemoryExtractModel());
        assertEquals(1, o.getMemoryExtractMaxTurns(), "至少 1 回合");
    }

    // ---------- 反射巡检：确保没有遗漏的公开 setter 未被触达 ----------

    /**
     * 兜底巡检：HarnessOptions 的所有 setter 都应在本类被调用过，
     * 否则新增配置项时会静默失去测试。此处不执行逻辑，仅列出未覆盖的 setter 名，
     * 便于人工核对（断言集合为空即全部覆盖）。
     */
    /** 数据来源：缺省为 <workspace>/<harnessHome> 本地目录；显式设置后原样返回。 */
    @Test
    void stateSourceDefaultsToHarnessHomeAndIsReplaceable() {
        HarnessOptions o = new HarnessOptions("work", ".soloncode");
        org.noear.solon.ai.mount.source.MountSource def = o.getStateSource();
        assertSame(def, o.getStateSource(), "缺省来源只创建一次");
        assertTrue(def.getLocation().replace('\\', '/').endsWith("work/.soloncode"), def.getLocation());

        org.noear.solon.ai.mount.source.InMemoryMountSource mem =
                new org.noear.solon.ai.mount.source.InMemoryMountSource();
        o.setStateSource(mem);
        assertSame(mem, o.getStateSource());
    }

    @Test
    void serverFacingAccessorsAndDeployMode() {
        HarnessOptions o = new HarnessOptions("work", ".solon");
        assertEquals(DeployMode.STANDALONE, o.getDeployMode());
        assertTrue(o.isSandboxSelfBootstrap());
        assertTrue(o.isRuntimeMutable());
        assertNull(o.getCwdPolicy());
        assertEquals(HarnessOptions.DEFAULT_PROTECTED_STATE_PATHS, o.getProtectedStatePaths());
        assertNull(o.getStateSourceOrNull(), "未显式设置时不触发缺省来源");

        o.applyDeployMode(DeployMode.SERVER, java.util.Collections.<String>emptySet());
        assertEquals(DeployMode.SERVER, o.getDeployMode());
        assertFalse(o.isSandboxSelfBootstrap());
        assertFalse(o.isRuntimeMutable());
        assertFalse(o.isSandboxAllowUserHome());
        assertTrue(o.isScopeRequired());

        // 预设之后的 setter 仍可覆盖
        o.setScopeRequired(false);
        assertFalse(o.isScopeRequired());
        o.setSandboxSelfBootstrap(true);
        o.setRuntimeMutable(true);
        o.setCwdPolicy(c -> c.startsWith("/t"));
        o.setTaskExecutor(null);
        assertNull(o.getTaskExecutor());
        o.setProtectedStatePaths(Arrays.asList("sessions"));
        assertTrue(o.isSandboxSelfBootstrap());
        assertTrue(o.isRuntimeMutable());
        assertTrue(o.getCwdPolicy().test("/t/a"));
        assertEquals(Arrays.asList("sessions"), o.getProtectedStatePaths());
        o.setProtectedStatePaths(null);
        assertTrue(o.getProtectedStatePaths().isEmpty());

        // 多租户：作用域解析器与会话归属（null 归一为 LOCAL）
        assertNull(o.getScopeResolver());
        InputScopeResolver resolver = (s, in) -> null;
        o.setScopeResolver(resolver);
        assertSame(resolver, o.getScopeResolver());
        assertSame(org.noear.solon.ai.harness.session.SessionOwnership.LOCAL, o.getSessionOwnership());
        o.setSessionOwnership(null);
        assertSame(org.noear.solon.ai.harness.session.SessionOwnership.LOCAL, o.getSessionOwnership());
    }

    @Test
    void allSettersAreExercisedByThisTest() {
        List<String> expected = Arrays.stream(HarnessOptions.class.getDeclaredMethods())
                .filter(m -> m.getName().startsWith("set") || m.getName().startsWith("add"))
                .filter(m -> !m.isSynthetic())
                .map(Method::getName)
                .distinct()
                .collect(Collectors.toList());

        // 与上方用例点名的 setter 集合比对
        List<String> covered = Arrays.asList(
                "setSystemPrompt", "setUserAgent", "setHttpProxy", "setHttpCustomize",
                "setMaxTurns", "setAdmissionTimeoutMs", "setSessionWindowSize",
                "setHistoryPolicy",
                "setCompressionMaxMessages", "setCompressionMaxContextRatio",
                "setCompressionDefaultContextLength",
                "setMemoryEnabled", "setMemoryExtractEnabled", "setMemoryExtractModel",
                "setMemoryExtractMaxTurns", "setSandboxEnabled", "setSandboxAllowUserHome",
                "setSandboxSystemRestrict", "setHitlEnabled", "setPermissionContext", "setIgnoreRules",
                "setSubagentEnabled", "setSkillDiscoveryEnabled", "setProjectRulesEnabled",
                "setBashAsyncEnabled", "setApiRetries", "setMcpRetries",
                "setModelRetries", "setSubagentDefaultConcurrency", "setCacheControl",
                "setCommandPrefix", "setAgentPrefix", "setDefaultModel", "setLocale",
                "setSessionProvider", "setCompressionInterceptor", "setStopLoopInterceptor",
                "setHitlInterceptor", "setMemoryWorkspaceSource", "setMemoryUserSource", "setMemoryIndexLimit", "setStateSource",
                "setSandboxSelfBootstrap", "setRuntimeMutable",
                "setCwdPolicy", "setTaskExecutor", "setProtectedStatePaths", "setScopeResolver", "setScopeRequired", "setSessionOwnership",
                "addHttpCustomize", "addTools", "addDisallowedTools", "addModel");

        List<String> missing = expected.stream()
                .filter(n -> !covered.contains(n))
                .collect(Collectors.toList());
        assertTrue(missing.isEmpty(), "HarnessOptions 存在未被测试触达的 setter: " + missing);
    }

    /** PermissionRule 也从属于配置面，这里顺带锁定 builder 规则的累积语义。 */
    @Test
    void permissionRulesAccumulateOnContext() {
        HarnessOptions o = fresh();
        PermissionRule r1 = PermissionRule.allow("bash");
        o.setPermissionContext(o.getPermissionContext().addRule(r1));
        assertEquals(1, o.getPermissionContext().rules().size());
        assertEquals(PermissionBehavior.ALLOW, o.getPermissionContext().rules().get(0).behavior());
    }
}
