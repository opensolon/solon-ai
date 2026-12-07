package features.ai.harness.all;

import com.sun.net.httpserver.HttpServer;
import features.ai.harness.all.HarnessHostContractTest.ManualExecutor;
import features.ai.harness.all.HarnessHostContractTest.RecordingSink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentEvent;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.react.intercept.HITLInterceptor;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.TaskNoticeProgram;
import org.noear.solon.ai.harness.agent.TaskNoticeEvent;
import org.noear.solon.ai.harness.agent.ToolName;
import org.noear.solon.ai.harness.host.HarnessHost;
import org.noear.solon.ai.harness.host.HostRun;
import org.noear.solon.ai.harness.host.RunOutcome;
import org.noear.solon.ai.harness.host.RunPrep;
import org.noear.solon.ai.harness.host.RunSink;
import org.noear.solon.ai.harness.host.SubmitResult;
import org.noear.solon.ai.harness.inbox.ProgramRound;
import org.noear.solon.ai.harness.inbox.Rendered;
import org.noear.solon.ai.harness.inbox.RoundResult;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.InputOrigin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** HarnessHost 对统一程序派发入口的集成契约。 */
class HarnessHostTaskWakeTest {
    @TempDir
    Path tmp;
    private final Map<String, AgentSession> sessions = new ConcurrentHashMap<>();

    private ChatConfig model() {
        ChatConfig model = new ChatConfig();
        model.setName("fake");
        model.setModel("fake-model");
        model.setApiUrl("http://localhost:1/v1");
        model.setApiKey("test");
        return model;
    }

    private HarnessEngine engine() throws Exception {
        return HarnessEngine.of(Files.createDirectories(tmp.resolve("ws")).toString(), tmp.resolve("home").toString())
                .sessionProvider((id, parentId, create) -> create ? sessions.computeIfAbsent(id, InMemoryAgentSession::of) : sessions.get(id))
                .modelAdd(model())
                .defaultModel("fake")
                .build();
    }

    @Test
    void programDispatcherUsesHostRouteAndTagsProgramInput() throws Exception {
        HarnessEngine engine = engine();
        AgentSession session = engine.getSession("s1");
        RecordingSink sink = new RecordingSink();
        ManualExecutor executor = new ManualExecutor();
        HarnessHost host = HarnessHost.builder().engines(k -> engine).sink(sink).executor(executor).build();
        try {
            host.warmup(Collections.singletonList("t"));
            engine.submitProgram(session, ProgramRound.of("task_notification", () -> Rendered.of(
                    HarnessInput.ofProgram(session, "NOTICE", "task_notification"))));
            assertTrue(executor.runNext(5_000), "派发输入应通过宿主配置的执行器");
            assertEquals(1, sink.started.size());
            HostRun run = sink.started.get(0);
            assertTrue(run.isProgram());
            assertTrue(run.getInput().isProgram());
            assertEquals("task_notification", run.getInput().getOrigin().getChannel());
            assertEquals("NOTICE", run.getInput().getText());
            assertFalse(run.getInput().isCommand());
            // 真正提交走 host.submit，开流任务保持异步；人工执行器可确定性运行该轮。
            assertTrue(executor.runNext(5_000));
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void programRunsFalseLeavesManualDispatchToCallerAndOrdinarySubmitUnchanged() throws Exception {
        HarnessEngine engine = engine();
        AgentSession session = engine.getSession("s1");
        RecordingSink sink = new RecordingSink();
        ManualExecutor executor = new ManualExecutor();
        HarnessHost host = HarnessHost.builder().engines(k -> engine).sink(sink).executor(executor)
                .programRuns(false).build();
        try {
            host.warmup(Collections.singletonList("t"));
            RoundResult dropped = engine.submitProgram(session,
                    ProgramRound.of("manual", () -> Rendered.of(HarnessInput.ofProgram(session, "MANUAL", "manual")))
                            .whenUnclaimed(ProgramRound.WhenUnclaimed.SKIP).whenBusy(ProgramRound.WhenBusy.DROP))
                    .get(5, TimeUnit.SECONDS);
            assertEquals(RoundResult.Reason.DROPPED, dropped.getReason());
            assertEquals("unclaimed", dropped.getDropCause());
            assertEquals(0, sink.started.size(), "禁用时不注册派发器，SKIP 程序轮不由 host 接管");

            SubmitResult ordinary = host.submit("t", "s1", HarnessInput.of("ordinary")
                    .origin(InputOrigin.channel("user")));
            assertNotNull(ordinary.getRun());
            assertTrue(executor.runNext(5_000));
            HostRun run = sink.started.get(0);
            assertFalse(run.isProgram());
            assertFalse(run.getInput().isProgram());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void heldTaskResultsReachSinkThroughHostExecutorOnlyWhenClaimed() throws Exception {
        HarnessEngine engine = engine();
        AgentSession session = engine.getSession("s1");
        Map<String, Object> item = new HashMap<>();
        item.put("taskId", "task-1");
        item.put("status", "success");
        List<Map<String, Object>> report = Collections.singletonList(item);
        CopyOnWriteArrayList<String> held = new CopyOnWriteArrayList<>();
        RecordingSink sink = new RecordingSink() {
            @Override
            public void taskHeld(String tenant, String sessionId, List<Map<String, Object>> r) {
                held.add(tenant + "/" + sessionId + "/" + r.get(0).get("taskId") + "=" + r.get(0).get("status"));
            }
        };
        ManualExecutor executor = new ManualExecutor();
        HarnessHost host = HarnessHost.builder().engines(k -> engine).sink(sink).executor(executor).build();
        try {
            host.warmup(Collections.singletonList("t"));
            TaskNoticeProgram.held(engine, session, report);
            assertTrue(held.isEmpty(), "只交给宿主执行器，不在任务线程上回调 sink");
            assertTrue(executor.runNext(5_000));
            assertEquals(Collections.singletonList("t/s1/task-1=success"), held);
            assertEquals(0, sink.started.size(), "只展示，不开轮");
        } finally {
            engine.shutdown();
        }

        HarnessEngine other = engine();
        CopyOnWriteArrayList<String> unclaimed = new CopyOnWriteArrayList<>();
        HarnessHost off = HarnessHost.builder().engines(k -> other).executor(Runnable::run).programRuns(false)
                .sink(new RecordingSink() {
                    @Override
                    public void taskHeld(String tenant, String sessionId, List<Map<String, Object>> r) {
                        unclaimed.add(sessionId);
                    }
                }).build();
        try {
            off.warmup(Collections.singletonList("t"));
            TaskNoticeProgram.held(other, other.getSession("s2"), report);
            assertTrue(unclaimed.isEmpty(), "未认领会话不提示");
        } finally {
            other.shutdown();
        }
    }

    @Test
    void expiredProgramWhileOpenBlockedCannotReplaceNewUserRun() throws Exception {
        HarnessEngine engine = HarnessEngine.of(Files.createDirectories(tmp.resolve("open-race-ws")).toString(),
                        Files.createDirectories(tmp.resolve("open-race-home")).toString())
                .sessionProvider((id, parentId, create) -> create
                        ? sessions.computeIfAbsent(id, InMemoryAgentSession::of) : sessions.get(id))
                .modelAdd(model()).defaultModel("fake").programDispatchTimeoutMs(500).programSweepIntervalMs(20).build();
        AgentSession session = engine.getSession("open-race-session");
        CountDownLatch programOpen = new CountDownLatch(1);
        CountDownLatch releaseProgramOpen = new CountDownLatch(1);
        RecordingSink sink = new RecordingSink() {
            @Override
            public RunSink open(HostRun run) {
                RunSink delegate = super.open(run);
                if (run.isProgram()) {
                    programOpen.countDown();
                    try {
                        assertTrue(releaseProgramOpen.await(10, TimeUnit.SECONDS), "test releases blocked program open");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }
                return delegate;
            }
        };
        ManualExecutor executor = new ManualExecutor();
        HarnessHost host = HarnessHost.builder().engines(k -> engine).sink(sink).executor(executor).build();
        try {
            host.warmup(Collections.singletonList("tenant"));
            CompletableFuture<RoundResult> result = engine.submitProgram(session, ProgramRound.of("blocked_open", () -> Rendered.of(
                    HarnessInput.ofProgram(session, "program", "blocked_open"))));
            CompletableFuture<Boolean> oldSubmission = CompletableFuture.supplyAsync(() -> {
                try {
                    return executor.runNext(5_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            });
            assertTrue(programOpen.await(5, TimeUnit.SECONDS), "program sink.open entered and is blocked");
            assertEquals(RoundResult.Reason.CANCELLED, result.get(5, TimeUnit.SECONDS).getReason());

            SubmitResult user = host.submit("tenant", "open-race-session", HarnessInput.of("user"));
            assertNotNull(user.getRun(), "new user round should be admitted after the old placeholder expires");
            releaseProgramOpen.countDown();
            assertTrue(oldSubmission.get(5, TimeUnit.SECONDS), "blocked old submission returns");
            user.getRun().cancel();
            assertTrue(executor.runNext(5_000), "run first scheduled task");
            assertTrue(executor.runNext(5_000), "run second scheduled task");
            assertEquals(RunOutcome.End.CANCELLED, user.getRun().await(Duration.ofSeconds(5)).getEnd(),
                    "old program completion must not replace active map entry or break user cancellation");
            assertEquals(2, sink.outcomes.size());
            assertTrue(sink.outcomes.stream().allMatch(o -> o.getEnd() == RunOutcome.End.CANCELLED && !o.isStreamOpened()),
                    "过期程序轮和被主动取消的用户轮都不应开流");
        } finally {
            releaseProgramOpen.countDown();
            engine.shutdown();
        }
    }

    @Test
    void expiredProgramPlaceholderDuringPrepareCancelsOnlyItsRun() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            requests.incrementAndGet();
            byte[] body = ("data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"fake\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":null}]}\n\n"
                    + "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"fake\","
                    + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}\n\n"
                    + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();

        ChatConfig model = new ChatConfig();
        model.setName("fake");
        model.setModel("fake");
        model.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
        model.setApiKey("test");
        HarnessEngine engine = HarnessEngine.of(Files.createDirectories(tmp.resolve("timeout-ws")).toString(),
                        Files.createDirectories(tmp.resolve("timeout-home")).toString())
                .sessionProvider((id, parentId, create) -> create
                        ? sessions.computeIfAbsent(id, InMemoryAgentSession::of) : sessions.get(id))
                .modelAdd(model).defaultModel("fake").programDispatchTimeoutMs(2000).programSweepIntervalMs(50).build();
        AgentSession session = engine.getSession("timeout-session");
        CountDownLatch preparing = new CountDownLatch(1);
        CountDownLatch releasePrepare = new CountDownLatch(1);
        RecordingSink sink = new RecordingSink() {
            @Override
            public RunSink open(HostRun run) {
                RunSink delegate = super.open(run);
                return new RunSink() {
                    @Override
                    public void prepare(RunPrep prep) {
                        if (prep.run().isProgram()) {
                            preparing.countDown();
                            try {
                                assertTrue(releasePrepare.await(10, TimeUnit.SECONDS), "test releases prepare latch");
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(e);
                            }
                        }
                        delegate.prepare(prep);
                    }

                    @Override
                    public void finished(RunOutcome outcome) {
                        delegate.finished(outcome);
                    }
                };
            }
        };
        ManualExecutor executor = new ManualExecutor();
        HarnessHost host = HarnessHost.builder().engines(k -> engine).sink(sink).executor(executor).build();
        try {
            host.warmup(Collections.singletonList("tenant"));
            engine.submitProgram(session, ProgramRound.of("test_timeout", () -> Rendered.of(
                    HarnessInput.ofProgram(session, "program prompt", "test_timeout"))));
            assertTrue(executor.runNext(5_000), "dispatcher submits the host run");
            CompletableFuture<Boolean> programRun = CompletableFuture.supplyAsync(() -> {
                try {
                    return executor.runNext(5_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            });
            assertTrue(preparing.await(5, TimeUnit.SECONDS), "program run entered prepare");
            Thread.sleep(2600); // exceeds the configured program admission timeout and sweep interval
            releasePrepare.countDown();
            assertTrue(programRun.get(5, TimeUnit.SECONDS), "program host task ran");

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (sink.outcomes.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(1, sink.outcomes.size(), "program run reports exactly one terminal outcome");
            assertEquals(RunOutcome.End.CANCELLED, sink.outcomes.get(0).getEnd(),
                    sink.outcomes.get(0) + " / " + sink.outcomes.get(0).getError());
            assertEquals(0, requests.get(), "expired program request must not reach the model");

            SubmitResult user = host.submit("tenant", "timeout-session", HarnessInput.of("ordinary user input"));
            assertNotNull(user.getRun(), "expiration must not leave the session occupied");
            assertTrue(executor.runNext(5_000));
            assertEquals(RunOutcome.End.COMPLETED, user.getRun().await(Duration.ofSeconds(10)).getEnd());
            assertEquals(1, requests.get(), "only the subsequent user round should call the model");
            assertEquals(2, sink.outcomes.size(), "user run also terminates normally");
        } finally {
            releasePrepare.countDown();
            engine.shutdown();
            server.stop(0);
        }
    }

    @Test
    void attachedProgramSuspendsWithApprovalCards() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            try {
                requests.incrementAndGet();
                byte[] body = ("data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"fake\","
                        + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,"
                        + "\"id\":\"call-task\",\"type\":\"function\",\"function\":{\"name\":\"task_start\","
                        + "\"arguments\":\"{\\\"agent_name\\\":\\\"general\\\",\\\"description\\\":\\\"approval test\\\",\\\"prompt\\\":\\\"child prompt\\\"}\"}}]},\"finish_reason\":null}]}\n\n"
                        + "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"fake\","
                        + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                        + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(body);
                }
            } finally {
                exchange.close();
            }
        });
        server.start();

        HarnessEngine engine = null;
        try {
            ChatConfig model = model();
            model.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
            engine = HarnessEngine.of(Files.createDirectories(tmp.resolve("ws")).toString(), tmp.resolve("home").toString())
                    .sessionProvider((id, parentId, create) -> create
                            ? sessions.computeIfAbsent(id, InMemoryAgentSession::of) : sessions.get(id))
                    .modelAdd(model).defaultModel("fake").programSweepIntervalMs(0)
                    .toolsAdd(ToolName.TOOL_TASK, ToolName.TOOL_HITL).hitlEnabled(true)
                    .hitlInterceptor(new HITLInterceptor().onSensitiveTool("task_start")).build();
            AgentSession session = engine.getSession("approval-session");
            RecordingSink sink = new RecordingSink();
            ManualExecutor executor = new ManualExecutor();
            HarnessEngine activeEngine = engine;
            HarnessHost host = HarnessHost.builder().engines(k -> activeEngine).sink(sink).executor(executor).build();
            assertEquals(1, host.warmup(Collections.singletonList("tenant")));
            CompletableFuture<RoundResult> result = engine.submitProgram(session, ProgramRound.of("approval", () ->
                    Rendered.of(HarnessInput.ofProgram(session, "start a task", "approval"))));
            assertTrue(executor.runNext(5_000));
            assertTrue(executor.runNext(5_000));

            RoundResult round = result.get(5, TimeUnit.SECONDS);
            assertEquals(RoundResult.Reason.SUSPENDED, round.getReason());
            assertTrue(round.isStarted());
            assertEquals(1, requests.get(), "审批通过前不得执行子任务");
            assertEquals(1, sink.outcomes.size());
            RunOutcome outcome = sink.outcomes.get(0);
            assertEquals(RunOutcome.End.COMPLETED, outcome.getEnd(), "挂起不是 Host 流取消");
            assertTrue(outcome.isStreamOpened());
            assertEquals(1, outcome.getHitlCards().size());
            assertEquals("task_start", outcome.getHitlCards().get(0).getToolName());
            assertEquals(Collections.singletonList(outcome.getHitlCards()), sink.hitls);
        } finally {
            if (engine != null) {
                engine.shutdown();
            }
            server.stop(0);
        }
    }

    @Test
    void completedTaskStartReachesHostAsTaskNoticeEventThroughProgramInbox() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch childArrived = new CountDownLatch(1);
        CountDownLatch releaseChild = new CountDownLatch(1);
        server.createContext("/v1/chat/completions", exchange -> {
            try {
                String request = readBody(exchange.getRequestBody());
                int n = requests.incrementAndGet();
                boolean childRequest = request.contains("\"content\":\"child task unique prompt\"");
                String response;
                if (n == 1) {
                    response = "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"fake\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call-task\",\"type\":\"function\",\"function\":{\"name\":\"task_start\",\"arguments\":\"{\\\"agent_name\\\":\\\"general\\\",\\\"description\\\":\\\"host event test\\\",\\\"prompt\\\":\\\"child task unique prompt\\\"}\"}}]},\"finish_reason\":null}]}\n\n"
                            + "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"fake\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2,\"total_tokens\":12}}\n\n"
                            + "data: [DONE]\n\n";
                } else {
                    // 子任务不能在父轮完成前结束：保证通知必须经程序收件箱再由 Host 开轮。
                    if (childRequest) {
                        childArrived.countDown();
                        try {
                            if (!releaseChild.await(15, TimeUnit.SECONDS)) {
                                throw new IOException("test did not release child response");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException(e);
                        }
                    }
                    response = "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"fake\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"done\"},\"finish_reason\":null}]}\n\n"
                            + "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"fake\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2,\"total_tokens\":12}}\n\n"
                            + "data: [DONE]\n\n";
                }
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(bytes);
                }
            } finally {
                exchange.close();
            }
        });
        server.start();

        HarnessEngine engine = null;
        try {
            ChatConfig model = new ChatConfig();
            model.setName("fake");
            model.setModel("fake");
            model.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
            model.setApiKey("test");
            engine = HarnessEngine.of(Files.createDirectories(tmp.resolve("e2e-ws")).toString(), tmp.resolve("e2e-home").toString())
                    .sessionProvider((id, parentId, create) -> create ? sessions.computeIfAbsent(id, InMemoryAgentSession::of) : sessions.get(id))
                    .modelAdd(model).defaultModel("fake").toolsAdd(ToolName.TOOL_TASK).taskCrossRound(true).build();
            CountDownLatch noticeReceived = new CountDownLatch(1);
            AtomicReference<HostRun> noticeRun = new AtomicReference<>();
            CompletableFuture<RunOutcome> noticeFinished = new CompletableFuture<>();
            RecordingSink sink = new RecordingSink() {
                @Override
                public void event(HostRun run, AgentEvent event) {
                    super.event(run, event);
                    if (event instanceof TaskNoticeEvent) {
                        noticeRun.set(run);
                        noticeReceived.countDown();
                    }
                }

                @Override
                public void runFinished(HostRun run, RunOutcome outcome) {
                    super.runFinished(run, outcome);
                    if (run == noticeRun.get()) {
                        noticeFinished.complete(outcome);
                    }
                }
            };
            HarnessEngine activeEngine = engine;
            HarnessHost host = HarnessHost.builder().engines(tenant -> activeEngine).sink(sink).build();
            host.openSession("tenant", "task-parent", null);
            SubmitResult submitted = host.submit("tenant", "task-parent", HarnessInput.of("start background task"));
            assertNotNull(submitted.getRun());
            assertTrue(childArrived.await(10, TimeUnit.SECONDS), "task_start 应启动子任务并发起子代理模型请求");
            assertNotNull(submitted.getRun().await(Duration.ofSeconds(15)));
            releaseChild.countDown();
            assertTrue(noticeReceived.await(15, TimeUnit.SECONDS), "完成通知应从程序收件箱进入 Host sink.event");
            HostRun run = noticeRun.get();
            assertNotNull(run);
            assertTrue(run.isProgram());
            assertEquals("task_notification", run.getInput().getOrigin().getChannel());
            assertTrue(sink.events.stream().anyMatch(TaskNoticeEvent.class::isInstance));
            RunOutcome notice = noticeFinished.get(15, TimeUnit.SECONDS);
            assertEquals(RunOutcome.End.COMPLETED, notice.getEnd());
            assertTrue(notice.isStreamOpened());
            assertTrue(notice.getHitlCards().isEmpty());
            assertTrue(requests.get() >= 3, "应实际完成父代理、子代理及通知轮请求");
        } finally {
            releaseChild.countDown();
            if (engine != null) {
                engine.shutdown();
            }
            server.stop(0);
        }
    }

    private static String readBody(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = input.read(buffer)) >= 0) {
            output.write(buffer, 0, count);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }
}
