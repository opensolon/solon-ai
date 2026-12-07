package org.noear.solon.ai.harness.extension.loop;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.command.ParsedCommand;
import org.noear.solon.ai.harness.HarnessExtension;

import org.noear.solon.ai.harness.command.CommandInput;
import org.noear.solon.ai.harness.command.CommandOutput;
import org.noear.solon.ai.harness.input.InputOutcome;
import org.noear.solon.ai.mount.source.FileMountSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * LoopExtension 装配与钩子契约：
 * 命令注册、加载、contributeSessionStatus 计数、onDetach 卸载 job 保留记录、job 名按实例防撞、
 * 开关只关工具、D2 任务级连续错误、D3 /loop pause|resume、/loop stop 仅在运行中才中断、
 * P1 摘除后在途一轮不得清空 tasks.json、P3 修改运行中的任务不并发也不丢新定义。
 */
class LoopExtensionTest {
    @TempDir
    Path workspace;

    private final Map<String, AgentSession> sessions = new ConcurrentHashMap<>();
    private LoopTestModel model;
    private HarnessEngine programEngine;

    @AfterEach
    void closeProgramEngine() {
        if (programEngine != null) programEngine.shutdown();
        if (model != null) model.close();
    }

    private HarnessEngine programEngine(LoopExtension loop, String answer) throws Exception {
        model = new LoopTestModel(answer);
        programEngine = HarnessEngine.of(workspace.toString(), workspace.resolve("home").toString())
                .sessionProvider((id, parentId, c) -> c ? sessions.computeIfAbsent(id, InMemoryAgentSession::of) : sessions.get(id))
                .modelAdd(model.config()).extensionAdd(loop).build();
        programEngine.getSession("s1");
        return programEngine;
    }

    /** 记录用户级中断（/loop stop 是否打断会话）。 */
    static final class InterruptProbe implements HarnessExtension {
        final AtomicInteger count = new AtomicInteger();

        @Override
        public void onSessionInterrupt(HarnessEngine engine, AgentSession session) {
            count.incrementAndGet();
        }
    }

    private HarnessEngine engine(HarnessExtension... extensions) {
        HarnessEngine.Builder b = HarnessEngine.of(workspace.toString(), workspace.resolve("home").toString())
                .sessionProvider((id, parentId, c) -> c ? sessions.computeIfAbsent(id, k -> InMemoryAgentSession.of(k)) : sessions.get(id));
        for (HarnessExtension e : extensions) {
            b.extensionAdd(e);
        }
        return b.build();
    }

    /** 按会话分存目录下全部会话文件的内容 */
    private String storeText() throws Exception {
        Path dir = workspace.resolve("loop");
        if (!Files.isDirectory(dir)) {
            return "";
        }
        StringBuilder buf = new StringBuilder();
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            for (Path p : (Iterable<Path>) files.sorted()::iterator) {
                buf.append(new String(Files.readAllBytes(p), "UTF-8"));
            }
        }
        return buf.toString();
    }

    private static LoopExtension.Builder builder(FakeJobManager jm) {
        return LoopExtension.builder().jobManager(jm == null ? null : jm.proxy);
    }

    // ==================== 装配 ====================

    @Test
    void attachRegistersCommandAndLoadsStore() throws Exception {
        Path store = workspace.resolve("tasks.json");
        Files.write(store, ("{\"version\":2,\"tasks\":[{\"id\":\"aaaa0001\",\"prompt\":\"p\",\"intervalMinutes\":5,"
                + "\"createdAt\":\"2026-01-01T00:00:00Z\",\"autoInterval\":false,\"enabled\":true,"
                + "\"sessionId\":\"s1\"}]}").getBytes("UTF-8"));
        FakeJobManager jm = new FakeJobManager();
        LoopExtension loop = builder(jm).store(FileMountSource.of(workspace), "loop", store.getFileName().toString()).build();

        HarnessEngine engine = engine(loop);

        assertNotNull(engine.getCommandRegistry().find("loop"), "/loop 命令应已注册");
        assertEquals(1, loop.list("s1").size(), "onAttach 必须加载 tasks.json");
        assertTrue(loop.scheduler().isJobRegistered("s1", loop.get("s1", "aaaa0001")), "启用任务必须注册 job");
        assertSame(loop, engine.addExtensionIfAbsent(builder(jm).build()), "按类型幂等");
        assertTrue(loop.getToolNames().containsAll(Arrays.asList("loop_add", "loop_list", "loop_control")),
                "向作用域守卫声明自己的工具");
    }

    @Test
    void storeDirUsesEngineStateSourceOnAttach() throws Exception {
        // 构建期装配不必先拿到引擎：store(dir) 在挂接时取 engine.getStateSource()
        Path state = workspace.resolve("state");
        LoopExtension loop = builder(null).store("loop").build();
        assertFalse(loop.scheduler().isPersistent(), "挂接前只在内存");

        HarnessEngine engine = HarnessEngine.of(workspace.toString(), workspace.resolve("home").toString())
                .sessionProvider((id, parentId, c) -> c ? sessions.computeIfAbsent(id, k -> InMemoryAgentSession.of(k)) : sessions.get(id))
                .stateSource(FileMountSource.of(state))
                .extensionAdd(loop)
                .build();

        assertTrue(loop.scheduler().isPersistent(), "挂接后落到引擎状态来源");
        loop.schedule("s1", LoopSpec.of("p").everyMinutes(5));
        assertTrue(Files.isRegularFile(state.resolve("loop").resolve("s1.json")), "写在 <stateSource>/loop/ 下");
        assertNotNull(engine.getCommandRegistry().find("loop"));
        assertThrows(IllegalArgumentException.class, () -> LoopExtension.builder().store(" "));
    }

    @Test
    void twoInstancesNeverShareJobNames() throws Exception {
        // 两个扩展实例共用同一个 JobManager，各自加载同 id、同会话的任务（如复制出来的 tasks.json）
        String json = "{\"version\":2,\"tasks\":[{\"id\":\"aaaa0001\",\"prompt\":\"p\",\"intervalMinutes\":5,"
                + "\"createdAt\":\"2026-01-01T00:00:00Z\",\"autoInterval\":false,\"enabled\":true,"
                + "\"sessionId\":\"s1\"}]}";
        Path storeA = workspace.resolve("a.json");
        Path storeB = workspace.resolve("b.json");
        Files.write(storeA, json.getBytes("UTF-8"));
        Files.write(storeB, json.getBytes("UTF-8"));
        FakeJobManager jm = new FakeJobManager();
        LoopExtension a = builder(jm).store(FileMountSource.of(workspace), "loop-a", storeA.getFileName().toString()).build();
        LoopExtension b = builder(jm).store(FileMountSource.of(workspace), "loop-b", storeB.getFileName().toString()).build();
        engine(a);
        engine(b);

        LoopTask ta = a.get("s1", "aaaa0001");
        LoopTask tb = b.get("s1", "aaaa0001");
        String nameA = a.scheduler().jobName("s1", ta);
        String nameB = b.scheduler().jobName("s1", tb);
        assertNotEquals(nameA, nameB, "JobManager 是 JVM 单例，不同实例同 id 任务不得撞名");
        assertTrue(nameA.startsWith("loop-") && nameA.endsWith(":s1:aaaa0001"), nameA);
        assertEquals(2, jm.jobs.size(), "两个 job 都必须注册上");

        a.removeAll("s1");
        assertFalse(jm.jobs.contains(nameA));
        assertTrue(jm.jobs.contains(nameB), "一个实例注销不得波及另一个实例的 job");
    }

    @Test
    void statusContributesTaskCount() {
        LoopExtension loop = builder(null).build();
        HarnessEngine engine = engine(loop);
        AgentSession s = engine.getSession("s1");

        assertEquals(0, engine.status(s).get(LoopExtension.STATUS_TASKS).intValue());
        loop.schedule("s1", LoopSpec.of("a").everyMinutes(5));
        LoopTask b = loop.schedule("s1", LoopSpec.of("b").everyMinutes(5)).getValue();
        loop.pause("s1", b.getId()); // 暂停的也计入
        assertEquals(2, engine.status(s).get(LoopExtension.STATUS_TASKS).intValue());
    }

    @Test
    void removeSessionStopsAndDeletesTasksOfThatSessionOnly() throws Exception {
        Path store = workspace.resolve("tasks.json");
        FakeJobManager jm = new FakeJobManager();
        LoopExtension loop = builder(jm).store(FileMountSource.of(workspace), "loop", store.getFileName().toString()).build();
        HarnessEngine engine = engine(loop);
        loop.schedule("s1", LoopSpec.of("a").everyMinutes(5));
        loop.schedule("s2", LoopSpec.of("b").everyMinutes(5));
        assertEquals(2, jm.jobs.size());

        engine.removeSession("s1");

        assertTrue(loop.list("s1").isEmpty(), "onSessionRemove 必须删除该会话的任务");
        assertEquals(1, loop.list("s2").size(), "其它会话不受影响");
        assertEquals(1, jm.jobs.size(), "该会话的 job 必须注销");
        String json = storeText();
        assertFalse(json.contains("\"s1\""), "存储里不得再有该会话");
        assertFalse(sessions.containsKey("s1"), "删除流程不得把会话建出来");

        engine.removeSession("s1"); // 幂等
    }

    @Test
    void detachUnloadsJobsButKeepsRecords() throws Exception {
        Path store = workspace.resolve("tasks.json");
        FakeJobManager jm = new FakeJobManager();
        LoopExtension loop = builder(jm).store(FileMountSource.of(workspace), "loop", store.getFileName().toString()).build();
        HarnessEngine engine = engine(loop);
        loop.schedule("s1", LoopSpec.of("p").everyMinutes(5));
        assertEquals(1, jm.jobs.size());

        engine.shutdown();

        assertTrue(jm.jobs.isEmpty(), "onDetach 必须卸载全部 job（否则带着已废引擎空转）");
        assertFalse(loop.hasActiveTasks());
        String json = storeText();
        assertTrue(json.contains("\"prompt\""), "存储记录必须保留（重启可恢复）");
    }

    @Test
    void disableOnlyTurnsOffTalent() {
        LoopExtension loop = builder(null).build();
        engine(loop);
        loop.setEnabled(false);

        // 停用扩展 = 引擎不再回调 onRequestAssemble（模型工具不挂），其余照常
        assertFalse(loop.isEnabled());
        assertTrue(loop.command().isEnabled(), "/loop 命令不受开关影响");
        assertNotNull(loop.schedule("s1", LoopSpec.of("p").everyMinutes(5)), "已有/新建定时任务照常");
    }

    // ==================== D2：任务级连续错误 ====================

    @Test
    void errorStreakIsPerTaskAndResetsOnSuccess() throws Exception {
        FakeJobManager jm = new FakeJobManager();
        LoopExtension loop = builder(jm).maxErrors(() -> 2).build();
        LoopTask a = loop.schedule("s1", LoopSpec.of("a").everyMinutes(5)).getValue();
        LoopTask b = loop.schedule("s1", LoopSpec.of("b").everyMinutes(5)).getValue();

        loop.scheduler().handleErrorForTest("s1", a, new RuntimeException("x"));
        assertEquals(1, a.getErrorStreak());
        assertEquals(0, b.getErrorStreak(), "A 的失败不得累计到 B");

        loop.scheduler().handleErrorForTest("s1", b, new RuntimeException("y"));
        assertTrue(a.isEnabled() && b.isEnabled(), "两个任务各失败一次都不应被停用（旧实现共用计数会停掉 B）");

        // A 成功一轮 → 清零
        programEngine(loop, "ok");
        loop.scheduler().doTrigger("s1", a, false);
        assertEquals(0, a.getErrorStreak(), "成功一轮必须清零");

        // B 再失败一次 → 达到阈值 2 → 停用并摘 job
        loop.scheduler().handleErrorForTest("s1", b, new RuntimeException("y"));
        assertFalse(b.isEnabled(), "连续失败达到阈值后停用");
        assertFalse(loop.scheduler().isJobRegistered("s1", b));
        assertTrue(a.isEnabled());
    }

    // ==================== 程序轮合同 ====================

    @Test
    void missingSessionIsSkippedWithoutCreatingIt() throws Exception {
        LoopExtension loop = builder(null).build();
        HarnessEngine engine = programEngine(loop, "ok");
        AtomicInteger dispatches = new AtomicInteger();
        engine.addProgramDispatcher("test-host", null, in -> dispatches.incrementAndGet());
        LoopTask task = loop.schedule("missing", LoopSpec.of("p")).getValue();

        loop.scheduler().doTrigger("missing", task, true);

        assertFalse(sessions.containsKey("missing"));
        assertEquals(0, dispatches.get());
        assertSkipped(task);
    }

    @Test
    void repeatedTicksWhileBusyDoNotQueueAndNextIdleTickRunsOnce() throws Exception {
        LoopExtension loop = builder(null).build();
        HarnessEngine engine = programEngine(loop, "ok");
        AtomicInteger dispatches = new AtomicInteger();
        engine.addProgramDispatcher("test-host", null, in -> {
            dispatches.incrementAndGet();
            call(engine.handle(in));
        });
        LoopTask task = loop.schedule("s1", LoopSpec.of("p")).getValue();
        InputOutcome user = engine.handle(HarnessInput.of(sessions.get("s1"), "user input"));
        assertEquals(InputOutcome.Kind.TASK, user.getKind());
        try {
            for (int i = 0; i < 5; i++) {
                loop.scheduler().doTrigger("s1", task, true);
            }
            assertSkipped(task);
            assertEquals(0, dispatches.get());
        } finally {
            user.discard();
        }
        assertTrue(engine.isIdle(sessions.get("s1")), "忙时触发不得留下待派发项");
        loop.scheduler().doTrigger("s1", task, true);
        assertEquals(1, dispatches.get());
        assertEquals(1, task.getCurrentIteration());
    }

    @Test
    void userTakingAdmissionAfterDispatchDropsTheTick() throws Exception {
        LoopExtension loop = builder(null).build();
        HarnessEngine engine = programEngine(loop, "ok");
        AtomicReference<InputOutcome.Kind> userKind = new AtomicReference<>();
        AtomicReference<InputOutcome.Kind> programKind = new AtomicReference<>();
        CountDownLatch handled = new CountDownLatch(1);
        engine.addProgramDispatcher("test-host", null, in -> {
            InputOutcome user = engine.handle(HarnessInput.of(in.getSession(), "user first"));
            userKind.set(user.getKind());
            try {
                InputOutcome program = engine.handle(in);
                programKind.set(program.getKind());
                program.discard();
            } finally {
                user.discard();
                handled.countDown();
            }
        });
        LoopTask task = loop.schedule("s1", LoopSpec.of("p")).getValue();
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> loop.scheduler().doTrigger("s1", task, false));
        assertTrue(handled.await(5, TimeUnit.SECONDS));
        assertEquals(InputOutcome.Kind.TASK, userKind.get());
        assertEquals(InputOutcome.Kind.REJECTED, programKind.get());
        assertSkipped(task);
        assertEquals(0, model.calls.get());
    }

    @Test
    void pausedBeforeRenderingIsNotDispatched() throws Exception {
        LoopExtension loop = builder(null).build();
        HarnessEngine engine = programEngine(loop, "ok");
        LoopTask task = loop.schedule("s1", LoopSpec.of("p")).getValue();
        AtomicInteger dispatches = new AtomicInteger();
        engine.addProgramDispatcher("test-host", sid -> {
            loop.pause(sid, task.getId());
            return true;
        }, in -> dispatches.incrementAndGet());

        loop.scheduler().doTrigger("s1", task, false);

        assertFalse(task.isEnabled());
        assertEquals(0, dispatches.get());
        assertSkipped(task);
    }

    @Test
    void pausedAfterRenderingIsRejectedBeforeAssembly() throws Exception {
        LoopExtension loop = builder(null).build();
        HarnessEngine engine = programEngine(loop, "ok");
        LoopTask task = loop.schedule("s1", LoopSpec.of("p")).getValue();
        engine.addProgramDispatcher("test-host", null, in -> {
            loop.pause("s1", task.getId());
            InputOutcome rejected = engine.handle(in);
            if (rejected.getKind() == InputOutcome.Kind.TASK) call(rejected);
        });

        loop.scheduler().doTrigger("s1", task, false);

        assertFalse(task.isEnabled());
        assertEquals(0, model.calls.get());
        assertSkipped(task);
    }

    @Test
    void failedModelRoundAccumulatesErrorsAndDisablesAtThreshold() throws Exception {
        LoopExtension loop = builder(new FakeJobManager()).maxErrors(() -> 2).build();
        programEngine(loop, "ok");
        model.fail = true;
        LoopTask task = loop.schedule("s1", LoopSpec.of("p")).getValue();

        loop.scheduler().doTrigger("s1", task, true);
        assertEquals(1, task.getErrorStreak());
        assertTrue(task.getLastResult().startsWith("error ["), task.getLastResult());
        assertEquals(0, task.getCurrentIteration());
        assertTrue(task.isEnabled());

        loop.scheduler().doTrigger("s1", task, true);
        assertFalse(task.isEnabled());
        assertFalse(loop.scheduler().isJobRegistered("s1", task));
    }

    @Test
    void oneShotIsConsumedOnlyByTheScheduledRound() throws Exception {
        LoopExtension loop = builder(new FakeJobManager()).build();
        programEngine(loop, "ok");
        LoopTask task = loop.schedule("s1", LoopSpec.of("p").cron("0 0 18 * * ?").oneShot(true)).getValue();

        loop.scheduler().doTrigger("s1", task, false);
        assertSame(task, loop.get("s1", task.getId()));
        loop.scheduler().doTrigger("s1", task, true);
        assertEquals(2, task.getCurrentIteration());
        assertNull(loop.get("s1", task.getId()));
        assertFalse(loop.scheduler().isJobRegistered("s1", task));
    }

    @Test
    void manualTriggerStillUsesTheWrapper() throws Exception {
        CountDownLatch settled = new CountDownLatch(1);
        LoopExtension loop = builder(null).triggerWrapper(r -> () -> {
            r.run();
            settled.countDown();
        }).build();
        programEngine(loop, "ok");
        LoopTask task = loop.schedule("s1", LoopSpec.of("p")).getValue();
        assertTrue(loop.trigger("s1", task.getId()).isOk());
        assertTrue(settled.await(5, TimeUnit.SECONDS));
        assertEquals("ok", task.getLastResult());
        assertEquals(1, task.getCurrentIteration());
    }

    private static void assertSkipped(LoopTask task) {
        assertEquals(0, task.getCurrentIteration());
        assertEquals(0, task.getErrorStreak());
        assertNull(task.getLastResult());
    }

    // ==================== P1：摘除后不得清空 tasks.json ====================

    @Test
    void inFlightRoundAfterDetachDoesNotWipeStore() throws Exception {
        Path store = workspace.resolve("tasks.json");
        LoopExtension loop = builder(null).store(FileMountSource.of(workspace), "loop", store.getFileName().toString()).build();
        HarnessEngine engine = programEngine(loop, "done");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        engine.addProgramDispatcher("test-host", null, in -> {
            InputOutcome outcome = engine.handle(in);
            entered.countDown();
            await(release);
            call(outcome);
        });
        LoopTask t = loop.schedule("s1", LoopSpec.of("keep-me").everyMinutes(5)).getValue();
        loop.schedule("s2", LoopSpec.of("keep-me-too").everyMinutes(5));

        Thread round = new Thread(() -> loop.scheduler().doTrigger("s1", t, false));
        round.start();
        assertTrue(entered.await(3, TimeUnit.SECONDS));

        engine.removeExtension(loop); // onDetach：清空内存表，不关闭收件箱
        release.countDown();          // 在途一轮此刻结束（成功路径会写盘）
        round.join(3000);
        assertFalse(round.isAlive());
        assertEquals("done", t.getLastResult());
        loop.removeAll("s2");          // 宿主删会话等调用，同样不得写盘

        String json = storeText();
        assertTrue(json.contains("keep-me") && json.contains("keep-me-too"),
                "摘除后任何写盘都必须跳过，否则以空快照覆盖文件：" + json);
    }

    @Test
    void reattachLoadsAgainAndPersistsAgain() throws Exception {
        Path store = workspace.resolve("tasks.json");
        LoopExtension loop = builder(null).store(FileMountSource.of(workspace), "loop", store.getFileName().toString()).build();
        HarnessEngine first = engine(loop);
        loop.schedule("s1", LoopSpec.of("a").everyMinutes(5));
        first.shutdown();

        engine(loop);               // 同一实例重新挂接
        assertEquals(1, loop.list("s1").size(), "重新挂接必须重新加载");
        loop.schedule("s1", LoopSpec.of("b").everyMinutes(5));
        String json = storeText();
        assertTrue(json.contains("\"b\""), "重新挂接后恢复写盘：" + json);
    }

    // ==================== P3：修改运行中的任务 ====================

    @Test
    void updatingRunningTaskNeitherRunsConcurrentlyNorLosesResult() throws Exception {
        LoopExtension loop = builder(new FakeJobManager()).build();
        AtomicInteger executions = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HarnessEngine engine = programEngine(loop, "result of v1");
        engine.addProgramDispatcher("test-host", null, in -> {
            InputOutcome outcome = engine.handle(in);
            executions.incrementAndGet();
            entered.countDown();
            await(release);
            call(outcome);
        });
        LoopTask old = loop.schedule("s1", LoopSpec.of("v1").everyMinutes(5)).getValue();

        Thread round = new Thread(() -> loop.scheduler().doTrigger("s1", old, false));
        round.start();
        assertTrue(entered.await(3, TimeUnit.SECONDS));

        LoopTask updated = loop.update("s1", old.getId(), LoopPatch.create().prompt("v2").everyMinutes(10)).getValue();
        assertSame(updated, loop.get("s1", old.getId()));
        assertTrue(updated.isRunning(), "新版本必须继承在途一轮的运行标记");

        for (int i = 0; i < 5; i++) {
            loop.scheduler().doTrigger("s1", updated, false);
        }
        assertEquals(1, executions.get(), "在途一轮未结束时，新版本不得并发执行");

        release.countDown();
        round.join(3000);
        assertFalse(updated.isRunning(), "在途一轮结束后释放的是同一把锁");
        assertEquals(1, updated.getCurrentIteration(), "本轮结果必须记到新版本上");
        assertEquals("result of v1", updated.getLastResult());
        assertEquals("v2", updated.getPrompt());
    }

    @Test
    void oneShotEditedMidRoundKeepsNewDefinition() throws Exception {
        LoopExtension loop = builder(new FakeJobManager()).build();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HarnessEngine engine = programEngine(loop, "ok");
        engine.addProgramDispatcher("test-host", null, in -> {
            InputOutcome outcome = engine.handle(in);
            entered.countDown();
            await(release);
            call(outcome);
        });
        LoopTask old = loop.schedule("s1", LoopSpec.of("once").cron("0 0 18 * * ?").oneShot(true)).getValue();

        Thread round = new Thread(() -> loop.scheduler().doTrigger("s1", old, true));
        round.start();
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        loop.update("s1", old.getId(), LoopPatch.create().prompt("once, edited").cron("0 0 20 * * ?"));
        release.countDown();
        round.join(3000);

        LoopTask kept = loop.get("s1", old.getId());
        assertNotNull(kept, "执行期间被修改过的一次性任务，不得按 id 连带删掉新定义");
        assertEquals("0 0 20 * * ?", kept.getCron());
        assertTrue(loop.scheduler().isJobRegistered("s1", kept), "新定义的 job 不得被旧版本摘掉");
    }

    @Test
    void supersededVersionNeverRunsAgain() throws Exception {
        LoopExtension loop = builder(new FakeJobManager()).build();
        programEngine(loop, "ok");
        LoopTask old = loop.schedule("s1", LoopSpec.of("v1").everyMinutes(5)).getValue();
        loop.update("s1", old.getId(), LoopPatch.create().prompt("v2"));

        loop.scheduler().doTrigger("s1", old, false); // 旧版本的错误重试 / 迟到回调
        assertEquals(0, model.calls.get(), "已被替换的旧版本不得再执行旧提示词");
        assertTrue(loop.scheduler().isJobRegistered("s1", loop.get("s1", old.getId())), "也不得摘掉新版本的 job");
    }

    private static void call(InputOutcome outcome) {
        assertDoesNotThrow(() -> { outcome.call(); });
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ==================== D3 与 stop 中断语义（命令层） ====================

    @Test
    void pauseResumeCommandTogglesTask() throws Exception {
        LoopExtension loop = builder(null).build();
        HarnessEngine engine = engine(loop);
        AgentSession s = engine.getSession("s1");
        LoopTask t = loop.schedule("s1", LoopSpec.of("p").everyMinutes(5)).getValue();

        StubContext ctx = new StubContext(s, "pause", t.getId());
        run(loop, engine, ctx);
        assertFalse(loop.get("s1", t.getId()).isEnabled(), "/loop pause 必须真的暂停");
        // 未指定语言：回执按默认语言（中文）输出
        assertTrue(ctx.output().contains("已暂停"), ctx.output());

        run(loop, engine, new StubContext(s, "resume", t.getId()));
        assertTrue(loop.get("s1", t.getId()).isEnabled(), "/loop resume 必须真的恢复");

        StubContext missing = new StubContext(s, "pause", "nope");
        run(loop, engine, missing);
        assertTrue(missing.output().contains("不存在"), missing.output());
    }

    @Test
    void stopNeverUserInterruptsSession() throws Exception {
        InterruptProbe probe = new InterruptProbe();
        LoopExtension loop = builder(null).build();
        HarnessEngine engine = engine(loop, probe);
        AgentSession s = engine.getSession("s1");

        LoopTask idle = loop.schedule("s1", LoopSpec.of("idle").everyMinutes(5)).getValue();
        run(loop, engine, new StubContext(s, "stop", idle.getId()));
        assertNull(loop.get("s1", idle.getId()));
        assertEquals(0, probe.count.get(), "任务空闲时停止不得打断用户当前这一轮");

        LoopTask busy = loop.schedule("s1", LoopSpec.of("busy").everyMinutes(5)).getValue();
        assertTrue(busy.tryStart());
        run(loop, engine, new StubContext(s, "stop", busy.getId()));
        assertNull(loop.get("s1", busy.getId()));
        // 运行中的定时轮次只做程序级取消（cancelStream）：不走用户中断（那会清空用户排队并写取消消息）
        assertEquals(0, probe.count.get(), "停止定时任务不得触发用户级中断");
        assertTrue(s.getMessages().isEmpty(), "不得补写「用户已取消」消息");
    }

    @Test
    void stopAllNeverUserInterruptsSession() throws Exception {
        InterruptProbe probe = new InterruptProbe();
        LoopExtension loop = builder(null).build();
        HarnessEngine engine = engine(loop, probe);
        AgentSession s = engine.getSession("s1");

        loop.schedule("s1", LoopSpec.of("a").everyMinutes(5));
        run(loop, engine, new StubContext(s, "stop-all"));
        assertTrue(loop.list("s1").isEmpty());
        assertEquals(0, probe.count.get());

        LoopTask b = loop.schedule("s1", LoopSpec.of("b").everyMinutes(5)).getValue();
        b.tryStart();
        run(loop, engine, new StubContext(s, "stop-all"));
        assertTrue(loop.list("s1").isEmpty());
        assertEquals(0, probe.count.get(), "stop-all 不得触发用户级中断（会清空用户排队）");
    }

    @Test
    void scheduleCommandParsesIntervalAndCron() throws Exception {
        LoopExtension loop = builder(null).build();
        HarnessEngine engine = engine(loop);
        AgentSession s = engine.getSession("s1");

        run(loop, engine, new StubContext(s, "2h", "--now", "check", "ci"));
        LoopTask t = loop.list("s1").get(0);
        assertEquals(120, t.getIntervalMinutes());
        assertTrue(t.isRunNow());
        assertEquals("check ci", t.getPrompt());

        StubContext bad = new StubContext(s, "cron:\"every day\"", "x");
        run(loop, engine, bad);
        assertTrue(bad.output().contains("创建失败"), bad.output());
        assertEquals(1, loop.list("s1").size());

        assertEquals(Integer.valueOf(1), LoopCommand.parseInterval("30s"));
        assertNull(LoopCommand.parseInterval("abc"));
    }

    @Test
    void unifiedSyntaxWithFlagsVerbsAndEscape() throws Exception {
        LoopExtension loop = builder(null).build();
        HarnessEngine engine = engine(loop);
        AgentSession s = engine.getSession("s1");

        run(loop, engine, new StubContext(s, "--every", "30m", "--now", "check", "ci"));
        LoopTask t = loop.list("s1").get(0);
        assertEquals(30, t.getIntervalMinutes());
        assertTrue(t.isRunNow());
        assertEquals("check ci", t.getPrompt());

        run(loop, engine, new StubContext(s, "--cron", "0 */5 * * * ? *", "check"));
        assertTrue(loop.list("s1").get(1).isCronMode());

        // 自然语言不被误认成子命令；「--」之后一律是提示词
        run(loop, engine, new StubContext(s, "list", "the", "files"));
        run(loop, engine, new StubContext(s, "--", "clear"));
        assertEquals(4, loop.list("s1").size());
        assertEquals("list the files", loop.list("s1").get(2).getPrompt());
        assertEquals("clear", loop.list("s1").get(3).getPrompt());

        StubContext list = new StubContext(s, "list");
        run(loop, engine, list);
        assertTrue(list.output().contains(t.getId()), list.output());

        run(loop, engine, new StubContext(s, "remove", t.getId()));
        assertNull(loop.get("s1", t.getId()));

        run(loop, engine, new StubContext(s, "clear"));
        assertTrue(loop.list("s1").isEmpty());
    }

    // ==================== 命令桩 ====================

    private static void run(LoopExtension loop, HarnessEngine engine, StubContext ctx) throws Exception {
        loop.command().execute(engine, ctx.in(), ctx);
    }

    /** 命令输出桩（收集回执），{@link #in()} 构造对应的只读输入 */
    static final class StubContext implements CommandOutput {
        final AgentSession session;
        final List<String> args;
        final List<String> out = new ArrayList<>();

        StubContext(AgentSession session, String... args) {
            this.session = session;
            this.args = Arrays.asList(args);
        }

        CommandInput in() {
            return CommandInput.of(HarnessInput.of(session, null), ParsedCommand.of("loop", args, null), null);
        }

        String output() {
            return String.join("\n", out);
        }

        @Override
        public void println(String text) {
            out.add(text);
        }

        @Override
        public void requestAgentTask(String prompt, String model) {
        }
    }
}
