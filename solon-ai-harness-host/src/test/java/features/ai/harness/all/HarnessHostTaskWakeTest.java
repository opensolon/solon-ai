package features.ai.harness.all;

import features.ai.harness.all.HarnessHostContractTest.ManualExecutor;
import features.ai.harness.all.HarnessHostContractTest.RecordingSink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.agent.TaskTalent;
import org.noear.solon.ai.harness.agent.TaskWakeHandler;
import org.noear.solon.ai.harness.extension.queue.QueueExtension;
import org.noear.solon.ai.harness.host.HarnessHost;
import org.noear.solon.ai.harness.host.HostRun;
import org.noear.solon.ai.harness.host.SubmitResult;
import org.noear.solon.ai.harness.input.HarnessInput;

import org.noear.snack4.ONode;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 后台子任务完成通知的唤醒（{@code HarnessHost} 开了后台轮次时自动注册）：通知以来源通道 task_notification
 * 的一条输入提交，空闲时开出一轮，忙时进积压、当前一轮结束后续发。
 */
class HarnessHostTaskWakeTest {

    @TempDir
    Path tmp;

    private final Map<String, AgentSession> sessions = new ConcurrentHashMap<>();

    private HarnessEngine engine() throws Exception {
        ChatConfig model = new ChatConfig();
        model.setName("fake");
        model.setModel("fake-model");
        model.setApiUrl("http://localhost:1/v1");
        model.setApiKey("test");
        return HarnessEngine.of(Files.createDirectories(tmp.resolve("ws")).toString(), tmp.resolve("home").toString())
                .sessionProvider((id, parentId, create) -> create ? sessions.computeIfAbsent(id, InMemoryAgentSession::of) : sessions.get(id))
                .modelAdd(model)
                .defaultModel("fake")
                .extensionAdd(QueueExtension.builder().build())
                .build();
    }

    /** 宿主为该会话注册的唤醒处理器（null = 没有认领，后台任务随本轮结束取消） */
    private static TaskWakeHandler wakeHandlerOf(HarnessEngine engine, AgentSession session) throws Exception {
        Method m = TaskTalent.class.getDeclaredMethod("wakeHandlerOf", AgentSession.class);
        m.setAccessible(true);
        return (TaskWakeHandler) m.invoke(engine.getTaskTalent(), session);
    }

    private static void await(Supplier<Boolean> cond, String message) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            if (cond.get()) {
                return;
            }
            Thread.sleep(20);
        }
        fail(message);
    }

    private static boolean isNotice(HostRun run) {
        return TaskTalent.SOURCE_TASK_NOTICE.equals(run.getInput().getOrigin().getChannel());
    }

    /** 一项任务报告（结构同 TaskTalent.META_TASK_REPORT） */
    private static List<Map<String, Object>> report() {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("taskId", "task-1");
        item.put("description", "查代码");
        item.put("status", TaskTalent.STATUS_SUCCESS);
        return Collections.singletonList(item);
    }

    /** 输入上带的任务报告里第一项的 taskId */
    private static String reportedTaskId(String attr) {
        assertNotNull(attr, "通知输入应带上任务报告");
        return ONode.ofJson(attr).get(0).get("taskId").getString();
    }

    @Test
    void idleSessionStartsRoundWithNotice() throws Exception {
        HarnessEngine engine = engine();
        AgentSession session = engine.getSession("s1");
        RecordingSink sink = new RecordingSink();
        ManualExecutor executor = new ManualExecutor();
        HarnessHost host = HarnessHost.builder().engines(k -> engine).sink(sink).executor(executor).build();
        try {
            host.warmup(Collections.singletonList("t"));
            TaskWakeHandler handler = wakeHandlerOf(engine, session);
            assertNotNull(handler, "开了后台轮次的宿主应认领会话的唤醒");

            assertTrue(handler.wake(session, "NOTICE", report(), null), "空闲时应受理");
            await(() -> sink.started.size() == 1, "应开出一轮");
            HostRun run = sink.started.get(0);
            assertTrue(isNotice(run), "来源通道为 task_notification");
            assertEquals("NOTICE", run.getInput().getText());
            assertEquals("task-1", reportedTaskId(run.getInput().getAttr(HarnessHost.ATTR_TASK_REPORT)));
            assertFalse(run.getInput().isCommand(), "通知不当命令");

            assertTrue(executor.runNext(5_000));
            await(() -> sink.outcomes.size() == 1, "本轮收尾");
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void busySessionDefersNoticeUntilRoundEnds() throws Exception {
        HarnessEngine engine = engine();
        AgentSession session = engine.getSession("s1");
        RecordingSink sink = new RecordingSink();
        ManualExecutor executor = new ManualExecutor();
        HarnessHost host = HarnessHost.builder().engines(k -> engine).sink(sink).executor(executor).build();
        try {
            SubmitResult first = host.submit("t", "s1", HarnessInput.of("hello"));
            assertNotNull(first.getRun(), "用户输入开出一轮（还没执行）");

            TaskWakeHandler handler = wakeHandlerOf(engine, session);
            assertTrue(handler.wake(session, "NOTICE", report(), null), "忙时进积压也算受理");
            assertEquals(1, sink.deferredInputs.size());
            assertEquals(TaskTalent.SOURCE_TASK_NOTICE, sink.deferredInputs.get(0).getOrigin().getChannel());

            // 当前一轮结束后续发通知
            assertTrue(executor.runNext(5_000));
            await(() -> sink.started.size() == 2, "通知应在当前一轮结束后续发");
            assertTrue(isNotice(sink.started.get(1)));
            assertEquals("task-1", reportedTaskId(sink.started.get(1).getInput().getAttr(HarnessHost.ATTR_TASK_REPORT)),
                    "续发时任务报告仍在");
            assertTrue(executor.runNext(5_000));
            await(() -> sink.outcomes.size() == 2, "通知的一轮收尾");
        } finally {
            engine.shutdown();
        }
    }
}
