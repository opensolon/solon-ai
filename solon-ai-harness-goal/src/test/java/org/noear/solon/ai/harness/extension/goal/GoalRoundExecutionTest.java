package org.noear.solon.ai.harness.extension.goal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.AbsHarnessExtension;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.agent.react.ReActOptionsAmend;
import org.noear.solon.ai.agent.react.ReActInterceptor;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.chat.message.ChatMessage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.harness.extension.goal.validate.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GoalRuntime 轮次执行与验证器链。
 *
 * <p>用真实执行通道（ProgramInbox）+ 内存会话驱动 runRound，覆盖守卫、预算收尾、
 * 完成复核、异常分级熔断与验证器链，不依赖 JobManager。</p>
 */
class GoalRoundExecutionTest {

    @TempDir Path workspace;
    private GoalInboxFixture model;
    private HarnessEngine harness;
    private final AgentSession session = InMemoryAgentSession.of("sess-round");

    @AfterEach
    void close() {
        if (harness != null) harness.shutdown();
        if (model != null) model.close();
    }

    private class FakeBridge {
        final List<String> prompts = new ArrayList<>();
        GoalOutcome next = TestOutcomes.ofText("ok");
        Exception failure;
        Runnable duringRound;
    }

    private GoalRuntime engine(FakeBridge bridge, int maxErrors) {
        if (bridge == null) {
            return new GoalRuntime(null, BudgetThresholds.defaults(), 3, maxErrors, false);
        }
        try {
            model = new GoalInboxFixture();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        harness = HarnessEngine.of(workspace.toString(), workspace.resolve("home").toString())
                .sessionProvider((id, parent, create) -> session)
                .modelAdd(model.model()).extensionAdd(new AbsHarnessExtension() {
                    @Override
                    public void onInput(HarnessEngine engine, HarnessInput input) {
                        bridge.prompts.add(input.getText());
                        model.text = bridge.next.getText();
                        model.tokens = bridge.next.getTokensUsed();
                    }

                    @Override
                    public void onRequestAssemble(HarnessEngine engine, String name, boolean delegated,
                                                  ReActOptionsAmend options) {
                        options.interceptorAdd(new ReActInterceptor() {
                            @Override
                            public void onAgentEnd(ReActTrace trace) {
                                if (bridge.duringRound != null) bridge.duringRound.run();
                                if (bridge.failure != null) throw new IllegalStateException(bridge.failure);
                                if (bridge.next.hasToolCalls()) {
                                    trace.getWorkingMemory().addMessage(ChatMessage.ofTool("ok", "write", "stub"));
                                }
                            }
                        });
                    }
                }).build();
        return new GoalRuntime(harness, BudgetThresholds.defaults(), 3, maxErrors, false);
    }

    private AgentSession session() {
        return session;
    }

    // ========== 守卫 ==========

    @Test
    void runRoundReturnsFalseWithoutGoal() {
        FakeBridge fb = new FakeBridge();
        assertFalse(engine(fb, 3).runRound(session()));
        assertTrue(fb.prompts.isEmpty());
    }

    @Test
    void runRoundRejectsReentrantCall() {
        FakeBridge fb = new FakeBridge();
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        e.attach(s, "目标", 0, 0, 0);
        // 模拟「上一轮仍在跑」的运行态标记
        s.attrs().put("session.goal.running", Boolean.TRUE);

        assertFalse(e.runRound(s));
        assertTrue(fb.prompts.isEmpty());
    }

    // ========== 正常轮次 ==========

    @Test
    void runRoundExecutesAndIncrementsIteration() {
        FakeBridge fb = new FakeBridge();
        fb.next = TestOutcomes.ofText("完成了第一步");
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        Goal gs = e.attach(s, "目标", 0, 0, 0);

        assertTrue(e.runRound(s));
        assertEquals(1, gs.getCurrentIteration());
        // 执行者返回真实 GoalOutcome，token 直接来自结果（不再靠文本长度估算）
        assertEquals(fb.next.getTokensUsed(), gs.getConsumedTokens());
        assertEquals("完成了第一步", gs.getLastResult());
        assertEquals(1, fb.prompts.size());
        // 运行态标记必须清理，否则后续轮次永远被判重入
        assertNull(s.attrs().get("session.goal.running"));
    }

    @Test
    void runRoundAccumulatesTokensAcrossRounds() {
        FakeBridge fb = new FakeBridge();
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        Goal gs = e.attach(s, "目标", 0, 0, 0);

        e.runRound(s);
        long afterFirst = gs.getConsumedTokens();
        fb.next = TestOutcomes.ofText("第二轮的文本明显更长一些用于累计验证");
        e.runRound(s);

        assertTrue(afterFirst > 0);
        assertTrue(gs.getConsumedTokens() > afterFirst, "跨轮应累计而非覆盖");
    }

    private static String text(int repeat) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < repeat; i++) {
            sb.append("进展内容");
        }
        return sb.toString();
    }

    @Test
    void runRoundRecordsStagnationOnRepeatedFingerprint() {
        FakeBridge fb = new FakeBridge();
        fb.next = TestOutcomes.ofText(text(60));
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        Goal gs = e.attach(s, "目标", 0, 0, 0);

        e.runRound(s);
        e.runRound(s);

        assertEquals(1, gs.getStagnationCount());
    }

    @Test
    void runRoundResetsStagnationWhenFingerprintChanges() {
        FakeBridge fb = new FakeBridge();
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        Goal gs = e.attach(s, "目标", 0, 0, 0);

        // 指纹按长度分桶（每 200 字符一档），两轮必须落在不同桶才判定"有进展"
        fb.next = TestOutcomes.ofText(text(30));
        e.runRound(s);
        fb.next = TestOutcomes.ofText(text(120));
        e.runRound(s);

        assertEquals(0, gs.getStagnationCount());
    }

    // ========== 完成判定与证据复核 ==========

    @Test
    void achievedGoalStopsRounds() {
        FakeBridge fb = new FakeBridge();
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        Goal gs = e.attach(s, "分析现状", 0, 0, 0);
        gs.achieve();

        assertFalse(e.runRound(s), "已达成的目标不再续行");
    }

    @Test
    void completionRejectedWithoutToolEvidenceForActionGoal() {
        FakeBridge fb = new FakeBridge();
        // 执行型目标 + 本轮无工具调用 → 完成声明被拒
        fb.next = TestOutcomes.ofText("我做完了");
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        Goal gs = e.attach(s, "创建一份文件", 0, 0, 0);
        // 模拟模型在工具执行中调用 goal_update(complete)
        fb.duringRound = gs::achieve;

        assertTrue(e.runRound(s), "驳回后目标回到活跃态，仍可继续");
        assertTrue(gs.getStatus().isActive());
        assertTrue(gs.getLastResult().contains("完成声明被拒绝"));
    }

    @Test
    void completionAcceptedWithToolEvidenceForActionGoal() {
        FakeBridge fb = new FakeBridge();
        fb.next = TestOutcomes.of(true, 10, "已创建文件");
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        Goal gs = e.attach(s, "创建一份文件", 0, 0, 0);
        fb.duringRound = gs::achieve;

        assertFalse(e.runRound(s));
        assertEquals(GoalStatus.ACHIEVED, gs.getStatus());
    }

    @Test
    void nonActionGoalNeedsNoEvidence() {
        FakeBridge fb = new FakeBridge();
        fb.next = TestOutcomes.ofText("分析完毕");
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        Goal gs = e.attach(s, "分析现状", 0, 0, 0);
        fb.duringRound = gs::achieve;

        assertFalse(e.runRound(s));
        assertEquals(GoalStatus.ACHIEVED, gs.getStatus());
    }

    /**
     * 跨入口契约：工具证据必须来自执行器返回值，而非会话 attrs 旁路。
     *
     * <p>旧实现靠宿主往 attrs 写 {@code _loop_last_has_tool_calls}，而只有桌面端写——
     * CLI/Web 恒不写，于是 {@code currentRoundHasActionEvidence} 返回 null，
     * {@code Boolean.FALSE.equals(null)} 为 false，goal_update(complete) 的校验静默失效。
     * 现在四个入口都必须显式提供，证据随返回值回流。</p>
     */
    @Test
    void actionEvidenceComesFromRoundResultNotSessionAttrs() {
        FakeBridge fb = new FakeBridge();
        fb.next = TestOutcomes.of(true, 7, "已写入");
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        e.attach(s, "创建一份文件", 0, 0, 0);

        e.runRound(s);

        assertEquals(Boolean.TRUE, e.currentRoundHasActionEvidence(s),
                "证据必须随返回值回流到 Goal");
    }

    /**
     * 时序敏感：上一轮的 TRUE 不得泄漏到本轮的执行期。
     *
     * <p>{@code goal_update(complete)} 是在 {@code execute} 内部（工具阶段）执行的，
     * 而本轮证据要到 {@code execute} 返回后才写入。若不在调用前置空，模型在「上轮有
     * 工具调用、本轮只有空谈」时会读到陈旧的 TRUE → 提前放行 → 本轮白跑后再被复核
     * 拒绝。本用例在 handler 内部读取（而非执行后断言），才能真正锁住该时序。</p>
     */
    @Test
    void previousRoundEvidenceMustNotLeakIntoCurrentRound() {
        FakeBridge fb = new FakeBridge();
        fb.next = TestOutcomes.of(true, 5, "第一轮确实执行了工具");
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        e.attach(s, "创建一份文件", 0, 0, 0);

        e.runRound(s);
        assertEquals(Boolean.TRUE, e.currentRoundHasActionEvidence(s), "首轮结束后应有 TRUE");

        // 第二轮：无工具调用；在 handler 执行期间读取，模拟 goal_update 在工具阶段取值
        Boolean[] duringRound = new Boolean[1];
        fb.next = TestOutcomes.of(false, 5, "本轮只说了说，没有实际动手");
        fb.duringRound = () -> duringRound[0] = e.currentRoundHasActionEvidence(s);
        e.runRound(s);

        assertNull(duringRound[0],
                "执行期间必须为 null：读到上一轮的 TRUE 会让完成声明被误放行");
        assertEquals(Boolean.FALSE, e.currentRoundHasActionEvidence(s),
                "本轮结束后应落定为 FALSE");
    }

    /** 执行器未执行工具时，必须得到明确的 FALSE（而非 null），否则完成校验会被跳过。 */
    @Test
    void absentToolEvidenceYieldsFalseNotNull() {
        FakeBridge fb = new FakeBridge();
        fb.next = TestOutcomes.ofText("我只说了说");
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        e.attach(s, "创建一份文件", 0, 0, 0);

        e.runRound(s);

        assertEquals(Boolean.FALSE, e.currentRoundHasActionEvidence(s),
                "无工具调用必须是 FALSE：null 会让 Boolean.FALSE.equals(null) 放过校验");
    }

    // ========== 预算守卫 ==========

    @Test
    void tokenBudgetExceededTriggersWrapUpAndStops() {
        FakeBridge fb = new FakeBridge();
        fb.next = TestOutcomes.ofText("最终总结");
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        Goal gs = e.attach(s, "分析现状", 100, 0, 0);
        gs.addTokens(200); // 已超预算
        e.commit(s, gs);

        assertFalse(e.runRound(s));
        // 一轮收尾（wrap-up），然后标记预算受限
        assertEquals(1, fb.prompts.size());
        assertEquals(GoalStatus.BUDGET_LIMITED, gs.getStatus());
    }

    @Test
    void iterationLimitStopsRounds() {
        FakeBridge fb = new FakeBridge();
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        Goal gs = e.attach(s, "分析现状", 0, 0, 1);
        gs.setCurrentIteration(1);
        e.commit(s, gs);

        assertFalse(e.runRound(s));
        assertTrue(fb.prompts.isEmpty(), "轮次超限应在执行前就停下");
        assertEquals(GoalStatus.ITERATION_LIMITED, gs.getStatus());
    }

    @Test
    void durationBudgetExceededTriggersWrapUp() throws Exception {
        FakeBridge fb = new FakeBridge();
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        // maxDurationMs=1：attach 后已必然超时，无需改内部时间戳
        Goal gs = e.attach(s, "分析现状", 0, 1, 0);
        Thread.sleep(5); // 确保 elapsed >= 1ms，避免同毫秒内取整
        e.commit(s, gs);

        assertFalse(e.runRound(s));
        assertEquals(1, fb.prompts.size());
        assertEquals(GoalStatus.BUDGET_LIMITED, gs.getStatus());
    }

    // ========== 异常分级熔断 ==========

    @Test
    void sameErrorTypeThreeTimesBlocks() {
        FakeBridge fb = new FakeBridge();
        GoalRuntime e = engine(fb, 99);
        AgentSession s = session();
        Goal gs = e.attach(s, "分析现状", 0, 0, 0);

        fb.failure = new IllegalStateException("boom");
        e.runRound(s);
        e.runRound(s);
        e.runRound(s);

        assertEquals(GoalStatus.BLOCKED, gs.getStatus());
    }

    @Test
    void nonRecoverableErrorBlocksAfterTwo() {
        FakeBridge fb = new FakeBridge();
        GoalRuntime e = engine(fb, 99);
        AgentSession s = session();
        Goal gs = e.attach(s, "分析现状", 0, 0, 0);

        // SSL 属于不可恢复错误：两次同类即熔断
        fb.failure = new javax.net.ssl.SSLHandshakeException("bad cert");
        e.runRound(s);
        e.runRound(s);

        assertEquals(GoalStatus.BLOCKED, gs.getStatus());
    }

    @Test
    void consecutiveErrorsThresholdBlocks() {
        FakeBridge fb = new FakeBridge();
        GoalRuntime e = engine(fb, 2);
        AgentSession s = session();
        Goal gs = e.attach(s, "分析现状", 0, 0, 0);

        // 两种不同类型错误各一次：同类型计数只有 1，但总数达到阈值 2
        fb.failure = new IllegalStateException("a");
        e.runRound(s);
        fb.failure = new IllegalArgumentException("b");
        e.runRound(s);

        assertEquals(GoalStatus.BLOCKED, gs.getStatus());
    }

    @Test
    void failedRoundClearsRunningFlag() {
        FakeBridge fb = new FakeBridge();
        fb.failure = new IllegalStateException("boom");
        GoalRuntime e = engine(fb, 3);
        AgentSession s = session();
        e.attach(s, "分析现状", 0, 0, 0);

        e.runRound(s);

        assertNull(s.attrs().get("session.goal.running"), "异常路径也必须清理重入标记");
    }

    @Test
    void errorSummaryIsTruncatedAndClassified() {
        assertEquals("IllegalStateException", GoalRuntime.extractErrorSummary(new IllegalStateException()));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            sb.append('x');
        }
        String summary = GoalRuntime.extractErrorSummary(new RuntimeException(sb.toString()));
        assertEquals(203, summary.length());
        assertTrue(summary.endsWith("..."));
    }

    @Test
    void nonRecoverableClassification() {
        assertTrue(GoalRuntime.isNonRecoverable("SSL"));
        assertTrue(GoalRuntime.isNonRecoverable("HTTP_4XX"));
        assertFalse(GoalRuntime.isNonRecoverable("HTTP_5XX"));
        assertFalse(GoalRuntime.isNonRecoverable(null));
    }

    // ========== 单槽读写与更新 ==========

    @Test
    void updateThrowsWhenNoGoal() {
        GoalRuntime e = engine(null, 3);
        assertThrows(IllegalStateException.class,
                () -> e.update(session(), "新目标", 0, 0));
    }

    @Test
    void updateReplacesObjectiveAndBudgets() {
        GoalRuntime e = engine(null, 3);
        AgentSession s = session();
        e.attach(s, "旧目标", 0, 0, 0);

        e.update(s, "新目标", 999, 7);

        Goal gs = e.state(s);
        assertEquals("新目标", gs.getObjective());
        assertEquals(999, gs.getMaxTokens());
        assertEquals(7, gs.getMaxIterations());
    }

    @Test
    void hasGoalFalseForTerminal() {
        GoalRuntime e = engine(null, 3);
        AgentSession s = session();
        Goal gs = e.attach(s, "目标", 0, 0, 0);
        assertTrue(e.hasGoal(s));

        gs.achieve();
        e.commit(s, gs);
        assertFalse(e.hasGoal(s), "终态不再算有活跃目标");
    }

    @Test
    void listenerReceivesChanges() {
        GoalRuntime e = engine(null, 3);
        AgentSession s = session();
        List<String> events = new ArrayList<>();
        e.addListener((sessionId, state, removed) ->
                events.add(state.getObjective() + ":" + removed));
        e.addListener(null); // null 监听器应被忽略

        Goal gs = e.attach(s, "目标A", 0, 0, 0);
        e.clear(s);

        assertFalse(events.isEmpty());
        assertTrue(events.get(0).startsWith("目标A:"));
        assertNotNull(gs);
    }

    @Test
    void snapshotViewCarriesContractKeys() {
        GoalRuntime e = engine(null, 3);
        AgentSession s = session();
        e.attach(s, "目标", 500, 0, 3);

        Map<String, Object> item = e.snapshot(s).toMap();

        assertEquals("GOAL", item.get("type"));
        assertEquals("目标", item.get("prompt"));
        assertEquals(500L, item.get("maxTokens"));
        // 预算明细在嵌套 goal 内（与前端 goal.* 约定对齐）
        Map<?, ?> goal = (Map<?, ?>) item.get("goal");
        assertEquals(3, goal.get("maxIterations"));
        assertEquals(500L, goal.get("maxTokens"));
    }

    @Test
    void countUnfinishedTodosHandlesMissingInputs() {
        GoalRuntime e = engine(null, 3);
        assertEquals(0, e.countUnfinishedTodos(null, "ws", "s1"));
        assertEquals(0, e.countUnfinishedTodos(null, "ws", null));
    }

    @Test
    void countUnfinishedCheckboxesCountsOnlyPending() {
        String todo = "- [ ] 未开始\n- [/] 进行中\n- [x] 已完成\n- 普通行\n";
        assertEquals(2, GoalRuntime.countUnfinishedCheckboxes(todo));
        assertEquals(0, GoalRuntime.countUnfinishedCheckboxes(null));
    }

    @Test
    void isTerminalStatusHandlesUnknown() {
        assertTrue(GoalRuntime.isTerminalStatus("ACHIEVED"));
        assertFalse(GoalRuntime.isTerminalStatus("PURSUING"));
        assertFalse(GoalRuntime.isTerminalStatus("NOT_A_STATUS"));
        assertFalse(GoalRuntime.isTerminalStatus(null));
    }

    @Test
    void isValidatorEnabledReflectsConstruction() {
        assertFalse(engine(null, 3).isValidatorEnabled());
        assertTrue(new GoalRuntime((org.noear.solon.ai.harness.HarnessEngine) null, BudgetThresholds.defaults(), 3, 3, true)
                .isValidatorEnabled());
    }

    // ========== 验证器 ==========

    @Test
    void noopValidatorAlwaysPasses() {
        assertTrue(new NoopValidator().validate("任意条件", null).isPassed());
    }

    /** 不应被调用的执行口（探测不到项目类型时不跑命令） */
    private static final org.noear.solon.ai.harness.extension.goal.validate.CommandRunner NEVER = (c, d) -> {
        throw new AssertionError("should not run: " + c);
    };

    @Test
    void validatorsWithoutWorkspaceAreInconclusive() {
        // 无工作目录：无法判定（不再「无信息即通过」），去向由 ValidatorPolicy 决定
        assertTrue(new BuildPassValidator(NEVER).validate("build", null).isInconclusive());
        assertTrue(new BuildPassValidator(NEVER).validate("build", "").isInconclusive());
        assertTrue(new TestsPassValidator(NEVER).validate("test", null).isInconclusive());
        assertFalse(new TestsPassValidator(NEVER).validate("test", "").isPassed());
    }

    @Test
    void buildValidatorPassesWhenNoBuildToolDetected() {
        // 临时目录既无 pom.xml 也无 build.gradle → 没有可编译的对象，通过
        assertTrue(new BuildPassValidator(NEVER).validate("build", System.getProperty("java.io.tmpdir")).isPassed());
    }

    @Test
    void testsValidatorFailsWhenNoBuildToolDetected() {
        // 未检测到项目类型时保守失败（明确的 FAILED，不是无法判定）
        ValidationResult r = new TestsPassValidator(NEVER)
                .validate("test", System.getProperty("java.io.tmpdir"));
        assertFalse(r.isPassed());
        assertFalse(r.isInconclusive());
    }

    @Test
    void commandValidatorMapsRunnerResult(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Files.write(dir.resolve("pom.xml"), "<project/>".getBytes());
        String wd = dir.toString();
        java.util.List<String> ran = new java.util.ArrayList<>();

        assertTrue(new BuildPassValidator((c, d) -> {
            ran.add(c + "@" + d);
            return org.noear.solon.ai.talents.cli.CommandResult.completed(0, "ok");
        }).validate("build", wd).isPassed());
        assertEquals("mvn compile -q -o@" + wd, ran.get(0), "命令在本轮工作目录下经执行口运行");

        ValidationResult failed = new BuildPassValidator((c, d) ->
                org.noear.solon.ai.talents.cli.CommandResult.completed(1, "ERROR x")).validate("build", wd);
        assertFalse(failed.isPassed());
        assertFalse(failed.isInconclusive());
        assertTrue(failed.getDetail().contains("exit=1"));

        assertTrue(new BuildPassValidator((c, d) ->
                org.noear.solon.ai.talents.cli.CommandResult.timedOut("slow")).validate("build", wd).isInconclusive());
        assertTrue(new BuildPassValidator((c, d) ->
                org.noear.solon.ai.talents.cli.CommandResult.failed("sandbox down")).validate("build", wd).isInconclusive());
        assertTrue(new BuildPassValidator((c, d) -> {
            throw new IllegalStateException("boom");
        }).validate("build", wd).isInconclusive(), "异常不再即通过");
    }

    @Test
    void validatorPolicyDecidesInconclusive() {
        GoalRuntime rt = new GoalRuntime((org.noear.solon.ai.harness.HarnessEngine) null,
                BudgetThresholds.defaults(), 3, 3, true);
        rt.registerValidator(c -> c.contains("x"),
                (c, d) -> ValidationResult.inconclusive("timeout"));

        // 缺省 FAIL_OPEN（本地编码体验不变）
        assertTrue(rt.validate("x", "/w").isPassed());

        rt.configureValidation(org.noear.solon.ai.harness.extension.goal.validate.ValidatorPolicy.FAIL_CLOSED, 0);
        ValidationResult r = rt.validate("x", "/w");
        assertFalse(r.isPassed());
        assertFalse(r.isInconclusive(), "策略处理后只剩通过/未通过");
        assertTrue(r.getDetail().contains("timeout"));

        // 验证器抛异常同样按「无法判定」走策略
        rt.registerValidator(c -> c.contains("y"), (c, d) -> {
            throw new RuntimeException("boom");
        });
        assertFalse(rt.validate("y", "/w").isPassed());
    }

    @Test
    void runtimeWithoutEngineHasNoCommandRunner() {
        GoalRuntime rt = new GoalRuntime((org.noear.solon.ai.harness.HarnessEngine) null,
                BudgetThresholds.defaults(), 3, 3, true, true);
        assertEquals(org.noear.solon.ai.talents.cli.CommandResult.Status.FAILED,
                rt.runValidationCommand("echo hi", "/tmp").getStatus());
    }

    @Test
    void validationResultValueSemantics() {
        ValidationResult passed = ValidationResult.passed();
        ValidationResult failed = ValidationResult.failed("原因");

        assertTrue(passed.isPassed());
        assertEquals("", passed.getDetail());
        assertFalse(failed.isPassed());
        assertEquals("原因", failed.getDetail());
    }
}
