package features.ai.harness;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import features.ai.harness.i18n.HarnessFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.react.AbsReActInterceptor;

import org.noear.solon.ai.agent.react.task.ReasonStartEvent;
import org.noear.solon.ai.agent.react.ReActOptionsAmend;
import org.noear.solon.ai.agent.react.ReActRequest;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.RunEndEvent;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.agent.session.SessionRuns;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.chat.ChatSession;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.prompt.PromptImpl;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.UserMessage;
import org.noear.solon.ai.chat.message.ToolMessage;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.HarnessExtension;
import org.noear.solon.ai.harness.InterruptMode;
import org.noear.solon.ai.harness.agent.TaskNoticeEvent;
import org.noear.solon.ai.harness.agent.TaskCompletionDelivery;
import org.noear.solon.ai.harness.agent.TaskTalent;
import org.noear.solon.ai.harness.agent.ToolName;
import org.noear.solon.ai.harness.util.TraceUtil;
import org.noear.solon.ai.harness.agent.TaskWrapEvent;
import org.noear.solon.ai.harness.command.BufferedCommandOutput;
import org.noear.solon.ai.harness.command.CommandInput;
import org.noear.solon.ai.harness.command.ParsedCommand;
import org.noear.solon.ai.harness.command.builtin.ClearCommand;
import org.noear.solon.ai.harness.inbox.ProgramDispatcher;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.InputOutcome;
import org.noear.solon.ai.harness.i18n.HarnessI18n;
import org.noear.solon.ai.harness.i18n.HarnessI18nKeys;
import org.noear.solon.ai.talents.cli.TerminalTalent;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 后台子任务（task_start / task_wait / task_stop）：不带 task_id 等全部、一次取回；超时只是先返回（已结束的照常取回）、
 * 单独停一个、父代理这一轮结束时取消没完成的并把结果补回索引；被取消的可带 task_id 接着做。
 *
 * <p>本地假模型：提示词含 slow 的第一次请求卡住（模拟子代理卡在长调用里、不再产出事件），
 * 含 fail-task 的返回 400（子任务失败），其余立即答 done。</p>
 */
public class TaskTalentBackgroundTest {
    private static final Pattern TASK_ID = Pattern.compile("<task_id>(task-[0-9a-f]{32})</task_id>");

    @TempDir
    Path ws;

    private HttpServer server;
    private ExecutorService httpPool;
    private final CountDownLatch slowArrived = new CountDownLatch(1);
    private final CountDownLatch releaseSlow = new CountDownLatch(1);
    private final AtomicBoolean slowSeen = new AtomicBoolean();
    private final List<HarnessEngine> engines = new ArrayList<>();


    @BeforeEach
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 卡住的请求不能挡住其他请求
        httpPool = Executors.newCachedThreadPool();
        server.setExecutor(httpPool);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    public void stop() {
        releaseSlow.countDown();
        engines.forEach(HarnessEngine::shutdown);
        server.stop(0);
        httpPool.shutdownNow();
    }

    private void handle(HttpExchange ex) throws IOException {
        String body = readBody(ex.getRequestBody());

        if (body.contains("tool-task")) {
            handleToolTask(ex, body);
            return;
        }
        if (body.contains("fail-task")) {
            byte[] bytes = "{\"error\":{\"message\":\"bad request\",\"type\":\"invalid_request_error\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(400, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
            return;
        }
        if (body.contains("slow-task") && slowSeen.compareAndSet(false, true)) {
            slowArrived.countDown();
            try {
                releaseSlow.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        // big-task：两个合计放得下、三个超过一次送达的预算（RESULT_BATCH_CHARS = 24K 字符）
        String content = body.contains("big-task") ? HarnessFixtures.repeat('x', 10_000) : "done";
        String message = "\"role\":\"assistant\",\"content\":\"" + content + "\"";
        String usage = "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}";
        if (body.replace(" ", "").contains("\"stream\":true")) {
            send(ex, "text/event-stream; charset=utf-8",
                    "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{" + message + "},\"finish_reason\":null}]}\n\n"
                            + "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]," + usage + "}\n\n"
                            + "data: [DONE]\n\n");
        } else {
            send(ex, "application/json", "{\"id\":\"x\",\"object\":\"chat.completion\",\"model\":\"m\",\"choices\":[{\"index\":0,\"message\":{"
                    + message + "},\"finish_reason\":\"stop\"}]," + usage + "}");
        }
    }

    /** tool-task 的模型请求数（第 1 次起命令，之后一律长等它） */
    private final AtomicInteger toolTaskRequests = new AtomicInteger();
    private final CountDownLatch waitIssued = new CountDownLatch(1);
    private static final Pattern CMD_ID = Pattern.compile("session_id: ([A-Za-z0-9_-]+)");

    /** 子代理先 bash_start 起一个长命令，之后反复 bash_wait 长等它（模拟卡在吞掉中断的工具里） */
    private void handleToolTask(HttpExchange ex, String body) throws IOException {
        int n = toolTaskRequests.incrementAndGet();
        final String name;
        final String args;
        if (n == 1) {
            name = "bash_start";
            args = "{\\\"command\\\":\\\"sleep 30\\\",\\\"yield_time_ms\\\":100}";
        } else {
            Matcher m = CMD_ID.matcher(body);
            String cmdId = null;
            while (m.find()) {
                cmdId = m.group(1);
            }
            name = "bash_wait";
            args = "{\\\"session_id\\\":\\\"" + cmdId + "\\\",\\\"yield_time_ms\\\":20000}";
            waitIssued.countDown();
        }

        String call = "\"tool_calls\":[{\"index\":0,\"id\":\"c" + n + "\",\"type\":\"function\",\"function\":{\"name\":\""
                + name + "\",\"arguments\":\"" + args + "\"}}]";
        String usage = "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}";
        if (body.replace(" ", "").contains("\"stream\":true")) {
            send(ex, "text/event-stream; charset=utf-8",
                    "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\"," + call + "},\"finish_reason\":null}]}\n\n"
                            + "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]," + usage + "}\n\n"
                            + "data: [DONE]\n\n");
        } else {
            send(ex, "application/json", "{\"id\":\"x\",\"object\":\"chat.completion\",\"model\":\"m\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                    + call + "},\"finish_reason\":\"tool_calls\"}]," + usage + "}");
        }
    }

    private static String readBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        for (int n; (n = in.read(buf)) > 0; ) {
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void send(HttpExchange ex, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }


    private static TaskTalent.SingleTaskOp op(int n, String prompt) {
        TaskTalent.SingleTaskOp op = HarnessFixtures.taskOp("explore", n);
        op.prompt = prompt;
        return op;
    }

    private HarnessEngine engine(Map<String, AgentSession> sessions) {
        return build(engineBuilder(sessions));
    }

    private HarnessEngine build(HarnessEngine.Builder builder) {
        HarnessEngine engine = builder.build();
        engines.add(engine);
        return engine;
    }

    private HarnessEngine.Builder engineBuilder(Map<String, AgentSession> sessions) {
        ChatConfig model = new ChatConfig();
        model.setName("srv");
        model.setModel("m");
        model.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
        model.setApiKey("test");

        return HarnessFixtures.builder(ws)
                .modelAdd(model)
                .defaultModel("srv")
                .toolsAdd(ToolName.TOOL_TASK)
                .sessionProvider((id, parentId, create) -> create ? sessions.computeIfAbsent(id, InMemoryAgentSession::of) : sessions.get(id))
                .extensionAdd(new HarnessExtension() {
                    @Override
                    public void onRequestAssemble(HarnessEngine engine, String agentName, boolean isDelegated, ReActOptionsAmend o) {
                        o.retryConfig(0, 0);
                    }
                });
    }

    /** 模拟父代理执行 task_start：按给定调用 id 调用，并像 ReAct 那样把工具结果放进父 trace 的工作记忆 */
    private static ToolResult start(TaskTalent talent, ReActTrace trace, String callId, TaskTalent.SingleTaskOp op, String cwd) {
        trace.setActingCallId(callId);
        ToolResult r = talent.taskStart(op, cwd, "s1", null);
        trace.getWorkingMemory().addMessage(new ToolMessage(r, TaskTalent.TOOL_TASK_START, callId, false));
        return r;
    }

    private static String cmdIdOf(ToolResult r) {
        Matcher m = Pattern.compile("session_id: (\\S+)").matcher(r.getContent());
        assertTrue(m.find() && r.getContent().contains("status: running"), r.getContent());
        return m.group(1);
    }

    private static String idOf(ToolResult r) {
        Matcher m = TASK_ID.matcher(r.getContent());
        assertTrue(m.find(), r.getContent());
        return m.group(1);
    }

    /** task_wait / task_stop 结果上的任务报告，每项缩成「taskId=status[/failureKind]」便于断言；没有报告时为 null */
    @SuppressWarnings("unchecked")
    private static List<String> reportOf(ToolResult r) {
        return outline((List<Map<String, Object>>) r.metas().get(TaskTalent.META_TASK_REPORT));
    }

    private static List<String> outline(List<Map<String, Object>> report) {
        if (report == null) {
            return null;
        }
        List<String> list = new ArrayList<>();
        for (Map<String, Object> item : report) {
            assertNotNull(item.get("description"), String.valueOf(item));
            assertNotNull(item.get("agentName"), String.valueOf(item));
            Object kind = item.get("failureKind");
            list.add(item.get("taskId") + "=" + item.get("status") + (kind == null ? "" : "/" + kind));
        }
        return list;
    }

    private static List<String> listOf(String... items) {
        return Arrays.asList(items);
    }

    private static List<TaskNoticeEvent> noticeEventsOf(List<Object> events) {
        List<TaskNoticeEvent> list = new ArrayList<>();
        for (Object e : events) {
            if (e instanceof TaskNoticeEvent) {
                list.add((TaskNoticeEvent) e);
            }
        }
        return list;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> indexItemOf(ReActTrace trace, String callId) {
        for (ChatMessage message : trace.getWorkingMemory().getMessages()) {
            if (message instanceof ToolMessage && callId.equals(((ToolMessage) message).getToolCallId())) {
                return ((List<Map<String, Object>>) message.getMetadataAs(TaskTalent.META_SUBTASKS)).get(0);
            }
        }
        throw new AssertionError("no tool message: " + callId);
    }

    /**
     * 超时只是先返回：已结束的照常取回，其余列出状态；父代理这一轮结束时，没完成的后台任务被取消（经代理拦截器），
     * 本轮任务的结果补回各自 task_start 的索引项；被取消的任务之后仍可带 task_id 接着做。
     */
    @Test
    @SuppressWarnings("unchecked")
    public void timeoutCollectsFinishedAndRoundEndCancelsTheRest() throws Throwable {
        Map<String, AgentSession> sessions = new ConcurrentHashMap<>();
        HarnessEngine engine = build(engineBuilder(sessions).taskCrossRound(false));
        TaskTalent talent = engine.getTaskTalent();

        AtomicReference<FluxSink<?>> sinkRef = new AtomicReference<>();
        List<Object> parentEvents = new CopyOnWriteArrayList<>();
        Disposable parentStream = Flux.create(sinkRef::set).subscribe(parentEvents::add);
        ReActTrace trace = traceWithSink(sinkRef.get());
        AgentSession parent = engine.getSession("s1");
        HarnessFixtures.bindTrace(parent, trace);
        HarnessFixtures.set(trace, "session", parent);

        try {
            String slowId = idOf(start(talent, trace, "call-slow", op(1, "slow-task"), ws.toString()));
            String fastId = idOf(start(talent, trace, "call-fast", op(2, "fast-task"), ws.toString()));
            assertTrue(slowArrived.await(10, TimeUnit.SECONDS), "慢任务应已发出模型请求");

            // 不指定 task_id 且超时：快的已结束，照常取回；慢的列出状态、继续跑
            ToolResult first = talent.taskWait(null, 3000, "s1", null);
            assertFalse(first.isError(), first.getContent());
            String out = first.getContent();
            assertTrue(out.contains("<task_id>" + fastId + "</task_id>") && out.contains("<result_status>success</result_status>"), out);
            assertTrue(out.contains(HarnessI18n.get(null, HarnessI18nKeys.TASK_WAIT_TIMEOUT)), out);
            assertTrue(out.contains("<background_tasks>") && out.contains("<task_id>" + slowId + "</task_id>")
                    && out.contains("<status>running</status>"), out);
            // 宿主读的报告：取回的在前、没取回的在后
            assertEquals(listOf(fastId + "=success", slowId + "=running"), reportOf(first));

            // 快的已取回：再等只剩慢的
            ToolResult timeout = talent.taskWait(null, 100, "s1", null);
            assertFalse(timeout.isError(), timeout.getContent());
            assertFalse(timeout.getContent().contains(fastId), timeout.getContent());
            assertTrue(timeout.getContent().contains("<status>running</status>"), timeout.getContent());
            assertEquals(listOf(slowId + "=running"), reportOf(timeout));

            // 父代理这一轮结束（拦截器）：慢任务被取消
            talent.getInterceptor().onAgentEnd(trace);

            assertEquals(TaskTalent.STATUS_SUCCESS, indexItemOf(trace, "call-fast").get("status"));
            Map<String, Object> slowItem = indexItemOf(trace, "call-slow");
            assertEquals(TaskTalent.STATUS_FAILURE, slowItem.get("status"), String.valueOf(slowItem));
            assertEquals("cancelled", slowItem.get("failureKind"), String.valueOf(slowItem));

            // 队列已清空
            ToolResult none = talent.taskWait(null, null, "s1", null);
            assertTrue(none.getContent().startsWith("WARNING: "));
            assertNull(reportOf(none), "不涉及任务的结果不带报告");
            ToolResult unknown = talent.taskWait(slowId, null, "s1", null);
            assertTrue(unknown.isError(), "上一轮的任务不能再等");
            assertNull(reportOf(unknown));

            // 放行后原线程退出；子会话记的结果与索引一致
            releaseSlow.countDown();
            Map<String, String> running = (Map<String, String>) HarnessFixtures.get(talent, "runningTasks");
            assertTrue(waitUntil(() -> running.containsKey(slowId) == false), "原子任务线程应已退出");
            Map<String, Object> meta = (Map<String, Object>) sessions.get(slowId).getContext().get(TaskTalent.META_SUBTASK);
            assertEquals("cancelled", meta.get("failureKind"), String.valueOf(meta));

            // 被取消的可带 task_id 接着做
            TaskTalent.SingleTaskOp again = new TaskTalent.SingleTaskOp();
            again.agent_name = "explore";
            again.prompt = "继续";
            again.task_id = slowId;
            trace.setActingCallId("call-resume");
            ToolResult resumed = talent.task(again, ws.toString(), "s1", null);
            assertFalse(resumed.isError(), resumed.getContent());
            assertTrue(resumed.getContent().contains("<task_id>" + slowId + "</task_id>"), resumed.getContent());

            // 包装事件标明委派方式，以本次调用为准：task_start 发起的为后台，同一任务改用 task 接着做就不是
            Map<String, Boolean> backgroundByCall = new HashMap<>();
            for (Object e : parentEvents) {
                if (e instanceof TaskWrapEvent) {
                    TaskWrapEvent w = (TaskWrapEvent) e;
                    Boolean prev = backgroundByCall.put(w.getParentCallId(), w.isBackground());
                    assertTrue(prev == null || prev == w.isBackground(), "同一次调用的事件标记一致: " + w.getParentCallId());
                }
            }
            assertEquals(Boolean.TRUE, backgroundByCall.get("call-fast"), String.valueOf(backgroundByCall));
            assertEquals(Boolean.TRUE, backgroundByCall.get("call-slow"), String.valueOf(backgroundByCall));
            assertEquals(Boolean.FALSE, backgroundByCall.get("call-resume"), String.valueOf(backgroundByCall));
        } finally {
            parentStream.dispose();
        }
    }

    /**
     * 不带 task_id：等全部结束、按启动顺序一次返回全部结果（主代理不必一个一个取）。
     * 部分失败整体算成功（失败的带 ERROR 与 failure_kind）；取回后没有待取回的。
     */
    @Test
    public void waitWithoutIdReturnsAllResultsAtOnce() throws Throwable {
        HarnessEngine engine = engine(new ConcurrentHashMap<>());
        TaskTalent talent = engine.getTaskTalent();

        AtomicReference<FluxSink<?>> sinkRef = new AtomicReference<>();
        Disposable parentStream = Flux.create(sinkRef::set).subscribe();
        ReActTrace trace = traceWithSink(sinkRef.get());
        HarnessFixtures.bindTrace(engine.getSession("s1"), trace);

        ExecutorService waiter = Executors.newSingleThreadExecutor();
        try {
            String slowId = idOf(start(talent, trace, "call-slow", op(1, "slow-task"), ws.toString()));
            String fastId = idOf(start(talent, trace, "call-fast", op(2, "fast-task"), ws.toString()));
            String failId = idOf(start(talent, trace, "call-fail", op(3, "fail-task"), ws.toString()));
            assertTrue(slowArrived.await(10, TimeUnit.SECONDS), "慢任务应已发出模型请求");

            Future<ToolResult> waiting = waiter.submit(() -> talent.taskWait(null, null, "s1", null));
            Thread.sleep(500);
            assertFalse(waiting.isDone(), "还有没结束的就不返回（快的、失败的早已结束）");

            releaseSlow.countDown();
            ToolResult all = waiting.get(10, TimeUnit.SECONDS);
            String out = all.getContent();
            assertFalse(all.isError(), "部分失败整体算成功: " + out);
            int slowAt = out.indexOf("<task_id>" + slowId + "</task_id>");
            int fastAt = out.indexOf("<task_id>" + fastId + "</task_id>");
            int failAt = out.indexOf("<task_id>" + failId + "</task_id>");
            assertTrue(slowAt >= 0 && fastAt > slowAt && failAt > fastAt, "三个结果都在、按启动顺序: " + out);
            assertTrue(out.contains("<failure_kind>"), "失败的带失败类型: " + out);
            assertFalse(out.contains("<background_tasks>"), "全部取回后不再列状态: " + out);
            List<String> report = reportOf(all);
            assertEquals(3, report.size(), String.valueOf(report));
            assertEquals(slowId + "=success", report.get(0));
            assertEquals(fastId + "=success", report.get(1));
            assertTrue(report.get(2).startsWith(failId + "=failure/"), "失败的带失败类型: " + report);

            assertTrue(talent.taskWait(null, null, "s1", null).getContent().startsWith("WARNING: "), "已全部取回");
            // 带 task_id 再取一次照样返回
            assertTrue(talent.taskWait(fastId, null, "s1", null).getContent().contains("<task_id>" + fastId + "</task_id>"));
        } finally {
            waiter.shutdownNow();
            parentStream.dispose();
        }
    }

    /** 取回的结果全部失败才算失败（同单个任务时跟着它） */
    @Test
    public void waitAllFailedIsError() throws Throwable {
        HarnessEngine engine = engine(new ConcurrentHashMap<>());
        TaskTalent talent = engine.getTaskTalent();

        AtomicReference<FluxSink<?>> sinkRef = new AtomicReference<>();
        Disposable parentStream = Flux.create(sinkRef::set).subscribe();
        ReActTrace trace = traceWithSink(sinkRef.get());
        HarnessFixtures.bindTrace(engine.getSession("s1"), trace);

        try {
            String a = idOf(start(talent, trace, "call-a", op(1, "fail-task a"), ws.toString()));
            String b = idOf(start(talent, trace, "call-b", op(2, "fail-task b"), ws.toString()));

            ToolResult r = talent.taskWait(null, 10_000, "s1", null);
            assertTrue(r.isError(), r.getContent());
            assertTrue(r.getContent().contains(a) && r.getContent().contains(b), r.getContent());
        } finally {
            parentStream.dispose();
        }
    }

    /**
     * task_stop：运行中的停下、视为已取回（之后不必再等），给出 task_id 可接着做；续跑撞车在入队时就拒绝；
     * 子代理用 bash_start 起的后台命令一并结束，别的会话起的不动。
     */
    @Test
    @SuppressWarnings("unchecked")
    public void stopRunningTask() throws Throwable {
        Map<String, AgentSession> sessions = new ConcurrentHashMap<>();
        HarnessEngine engine = engine(sessions);
        TaskTalent talent = engine.getTaskTalent();

        AtomicReference<FluxSink<?>> sinkRef = new AtomicReference<>();
        Disposable parentStream = Flux.create(sinkRef::set).subscribe();
        ReActTrace trace = traceWithSink(sinkRef.get());
        HarnessFixtures.bindTrace(engine.getSession("s1"), trace);
        TerminalTalent terminal = engine.getTerminalTalent();
        String parentCmd = null;

        try {
            String slowId = idOf(start(talent, trace, "call-slow", op(1, "slow-task"), ws.toString()));
            assertTrue(slowArrived.await(10, TimeUnit.SECONDS), "慢任务应已发出模型请求");

            // 子代理（子会话 id 即 task_id）与父会话各起一个后台命令
            String childCmd = cmdIdOf(terminal.bashStart("sleep 30", null, 0, 1000, 60_000, ws.toString(), slowId, null));
            parentCmd = cmdIdOf(terminal.bashStart("sleep 30", null, 0, 1000, 60_000, ws.toString(), "s1", null));

            // 仍在跑：同一任务再启动会被拒
            TaskTalent.SingleTaskOp dup = op(2, "继续");
            dup.task_id = slowId;
            ToolResult busy = talent.taskStart(dup, ws.toString(), "s1", null);
            assertTrue(busy.isError() && busy.getContent().contains(slowId), busy.getContent());

            // 并发已满：进入排队，提示说已排队而不是已在运行；停掉排队的不影响运行中的
            talent.setDefaultConcurrency(1);
            ToolResult queued = start(talent, trace, "call-queued", op(3, "queued-task"), ws.toString());
            assertTrue(queued.getContent().contains("<status>queued</status>")
                    && queued.getContent().contains(HarnessI18n.get(null, HarnessI18nKeys.TASK_START_QUEUED_HINT)), queued.getContent());
            assertFalse(queued.getContent().contains(HarnessI18n.get(null, HarnessI18nKeys.TASK_START_HINT)), queued.getContent());
            String queuedId = idOf(queued);
            ToolResult unqueued = talent.taskStop(queuedId, "s1", null);
            assertFalse(unqueued.isError());
            // 没跑起来的：给模型的文本不带失败类型，报告里写明是被停止
            assertEquals(listOf(queuedId + "=failure/cancelled"), reportOf(unqueued));

            ToolResult stopped = talent.taskStop(slowId, "s1", null);
            assertFalse(stopped.isError(), stopped.getContent());
            assertTrue(stopped.getContent().contains("<task_id>" + slowId + "</task_id>")
                    && stopped.getContent().contains("<failure_kind>cancelled</failure_kind>"), stopped.getContent());
            assertEquals(listOf(slowId + "=failure/cancelled"), reportOf(stopped));
            assertTrue(talent.taskWait(null, null, "s1", null).getContent().startsWith("WARNING: "), "停下的视为已取回");

            // 模型请求仍卡在服务端（未放行）：取消后子任务线程照样退出，后台命令随之结束
            Map<String, String> running = (Map<String, String>) HarnessFixtures.get(talent, "runningTasks");
            assertTrue(waitUntil(() -> running.containsKey(slowId) == false), "原子任务线程应已退出");
            Map<String, Object> meta = (Map<String, Object>) sessions.get(slowId).getContext().get(TaskTalent.META_SUBTASK);
            assertEquals(TaskTalent.STATUS_FAILURE, meta.get("status"), String.valueOf(meta));
            assertEquals("cancelled", meta.get("failureKind"), String.valueOf(meta));

            String child = terminal.bashWait(childCmd, null, 0, 1000).getContent();
            assertTrue(child.contains("status: completed") && child.contains("terminated: true"), "子代理的后台命令应已结束: " + child);
            String other = terminal.bashWait(parentCmd, null, 0, 1000).getContent();
            assertTrue(other.contains("status: running"), "别的会话起的命令不动: " + other);
        } finally {
            if (parentCmd != null) {
                terminal.bashStop(parentCmd, null, 1000);
            }
            parentStream.dispose();
        }
    }

    /**
     * 子代理卡在吞掉中断的工具里（bash_wait 长等）时 task_stop：子代理不再往下推理、线程退出，它起的后台命令随之结束。
     * （真实对话 T6：停止后子代理还在反复调 bash_wait，命令一直跑。）
     */
    @Test
    @SuppressWarnings("unchecked")
    public void stopWhileSubagentBlockedInTool() throws Throwable {
        Map<String, AgentSession> sessions = new ConcurrentHashMap<>();
        HarnessEngine engine = engine(sessions);
        engine.setBashAsyncEnabled(true);
        TaskTalent talent = engine.getTaskTalent();

        AtomicReference<FluxSink<?>> sinkRef = new AtomicReference<>();
        List<Object> parentEvents = new CopyOnWriteArrayList<>();
        Disposable parentStream = Flux.create(sinkRef::set).subscribe(parentEvents::add);
        ReActTrace trace = traceWithSink(sinkRef.get());
        HarnessFixtures.bindTrace(engine.getSession("s1"), trace);

        try {
            TaskTalent.SingleTaskOp op = HarnessFixtures.taskOp("general", 1);
            op.prompt = "tool-task";
            String id = idOf(start(talent, trace, "call-tool", op, ws.toString()));
            assertTrue(waitIssued.await(10, TimeUnit.SECONDS), "子代理应已开始 bash_wait");
            // 让 bash_wait 真正进入等待
            Thread.sleep(500);

            ToolResult stopped = talent.taskStop(id, "s1", null);
            assertTrue(stopped.getContent().contains("<failure_kind>cancelled</failure_kind>"), stopped.getContent());
            int requestsAtStop = toolTaskRequests.get();

            Map<String, String> running = (Map<String, String>) HarnessFixtures.get(talent, "runningTasks");
            assertTrue(waitUntil(() -> running.containsKey(id) == false), "子任务线程应已退出");
            assertEquals(requestsAtStop, toolTaskRequests.get(), "停止后子代理不应再请求模型");

            TerminalTalent terminal = engine.getTerminalTalent();
            assertEquals(0, terminal.stopCommandsOf(id, "check"), "子代理起的后台命令应已随停止结束");

            // 结束事件照常转给宿主，并能读出「被停止」（实时显示被中断，不是绿勾）
            RunEndEvent end = null;
            for (Object e : parentEvents) {
                if (e instanceof TaskWrapEvent && ((TaskWrapEvent) e).getRealEvent() instanceof RunEndEvent) {
                    end = (RunEndEvent) ((TaskWrapEvent) e).getRealEvent();
                }
            }
            assertNotNull(end, "被停止的子任务也要转发结束事件");
            assertEquals("cancelled", TaskTalent.failureKindOf(end));
            assertTrue(TaskTalent.isStopKind(TaskTalent.failureKindOf(end)));
        } finally {
            parentStream.dispose();
        }
    }

    /**
     * 同一轮里停掉一个后台任务、再用 task_start 带原 task_id 续跑：轮次结束时两次调用的索引项都要补上各自的结果
     * （真实对话 T6：前一次被后一次覆盖，刷新后没有结果、显示红叉）。
     */
    @Test
    @SuppressWarnings("unchecked")
    public void roundEndSettlesEveryCallOfResumedTask() throws Throwable {
        Map<String, AgentSession> sessions = new ConcurrentHashMap<>();
        HarnessEngine engine = engine(sessions);
        TaskTalent talent = engine.getTaskTalent();

        AtomicReference<FluxSink<?>> sinkRef = new AtomicReference<>();
        Disposable parentStream = Flux.create(sinkRef::set).subscribe();
        ReActTrace trace = traceWithSink(sinkRef.get());
        AgentSession parent = engine.getSession("s1");
        HarnessFixtures.bindTrace(parent, trace);
        HarnessFixtures.set(trace, "session", parent);

        try {
            String id = idOf(start(talent, trace, "call-first", op(1, "slow-task"), ws.toString()));
            assertTrue(slowArrived.await(10, TimeUnit.SECONDS), "慢任务应已发出模型请求");
            assertFalse(talent.taskStop(id, "s1", null).isError());

            Map<String, String> running = (Map<String, String>) HarnessFixtures.get(talent, "runningTasks");
            assertTrue(waitUntil(() -> running.containsKey(id) == false), "原子任务线程应已退出");

            TaskTalent.SingleTaskOp again = op(2, "继续");
            again.task_id = id;
            assertEquals(id, idOf(start(talent, trace, "call-second", again, ws.toString())));
            ToolResult second = talent.taskWait(id, null, "s1", null);
            assertFalse(second.isError(), second.getContent());

            talent.getInterceptor().onAgentEnd(trace);

            Map<String, Object> first = indexItemOf(trace, "call-first");
            assertEquals(TaskTalent.STATUS_FAILURE, first.get("status"), String.valueOf(first));
            assertEquals("cancelled", first.get("failureKind"), String.valueOf(first));
            assertEquals(TaskTalent.STATUS_SUCCESS, indexItemOf(trace, "call-second").get("status"));
        } finally {
            parentStream.dispose();
        }
    }

    /**
     * 父代理异常退出（拦截器的结束回调被跳过）：引擎在运行句柄注销后兜底取消没完成的后台任务；
     * 会话又有运行流（下一轮已开出）时不动，留给那一轮收尾。
     */
    @Test
    @SuppressWarnings("deprecation")
    public void engineBackstopCancelsWhenAgentEndSkipped() throws Throwable {
        Map<String, AgentSession> sessions = new ConcurrentHashMap<>();
        HarnessEngine engine = build(engineBuilder(sessions).taskCrossRound(false));
        TaskTalent talent = engine.getTaskTalent();

        AtomicReference<FluxSink<?>> sinkRef = new AtomicReference<>();
        Disposable parentStream = Flux.create(sinkRef::set).subscribe();
        ReActTrace trace = traceWithSink(sinkRef.get());
        AgentSession parent = engine.getSession("s1");
        HarnessFixtures.bindTrace(parent, trace);

        try {
            String slowId = idOf(start(talent, trace, "call-slow", op(1, "slow-task"), ws.toString()));
            assertTrue(slowArrived.await(10, TimeUnit.SECONDS), "慢任务应已发出模型请求");

            // 引擎装配的请求（AdmittedRequest），模拟它的运行已结束、只剩 afterRun 回调
            ReActRequest request = engine.prompt("hi", engine.getMainAgent()).session(parent);

            Disposable nextRun = () -> { };
            SessionRuns.attach(parent, nextRun);
            try {
                HarnessFixtures.invoke(request, "afterRun", new Class<?>[0]);
            } finally {
                SessionRuns.detach(parent, nextRun);
            }
            ToolResult still = talent.taskWait(slowId, 100, "s1", null);
            assertTrue(still.getContent().contains("<status>running</status>"), "下一轮已开出时不能动: " + still.getContent());

            HarnessFixtures.invoke(request, "afterRun", new Class<?>[0]);

            Map<String, Object> slowItem = indexItemOf(trace, "call-slow");
            assertEquals(TaskTalent.STATUS_FAILURE, slowItem.get("status"), String.valueOf(slowItem));
            assertEquals("cancelled", slowItem.get("failureKind"), String.valueOf(slowItem));
            assertTrue(talent.taskWait(null, null, "s1", null).getContent().startsWith("WARNING: "), "兜底后队列已清空");
        } finally {
            parentStream.dispose();
        }
    }

    /**
     * 本轮内自动送达：推理前把已结束、未取回的结果合成一条自动通知（user 角色、source=task_notification）追加到末尾，
     * 附上其余仍在运行的状态；同一结果只送一次，送达后 task_wait 不再返回它。
     * 同时向父流推一个带任务报告的 TaskNoticeEvent（宿主据此结算跨轮任务的展示）。
     */
    @Test
    public void finishedResultsAreDeliveredBeforeReasoning() throws Throwable {
        HarnessEngine engine = engine(new ConcurrentHashMap<>());
        TaskTalent talent = engine.getTaskTalent();

        AtomicReference<FluxSink<?>> sinkRef = new AtomicReference<>();
        List<Object> parentEvents = new CopyOnWriteArrayList<>();
        Disposable parentStream = Flux.create(sinkRef::set).subscribe(parentEvents::add);
        ReActTrace trace = traceWithSink(sinkRef.get());
        AgentSession parent = engine.getSession("s1");
        HarnessFixtures.bindTrace(parent, trace);
        HarnessFixtures.set(trace, "session", parent);

        try {
            String slowId = idOf(start(talent, trace, "call-slow", op(1, "slow-task"), ws.toString()));
            String fastId = idOf(start(talent, trace, "call-fast", op(2, "fast-task"), ws.toString()));
            assertTrue(slowArrived.await(10, TimeUnit.SECONDS), "慢任务应已发出模型请求");
            Map<String, String> running = runningOf(talent);
            assertTrue(waitUntil(() -> running.containsKey(fastId) == false), "快任务应已结束");

            int before = trace.getWorkingMemory().getMessages().size();
            talent.getInterceptor().onReasonStart(trace, new StringBuilder());
            List<ChatMessage> messages = trace.getWorkingMemory().getMessages();
            assertEquals(before + 1, messages.size());
            ChatMessage notice = messages.get(messages.size() - 1);
            assertTrue(isNotice(notice), String.valueOf(notice));
            String text = notice.getContent();
            assertTrue(text.startsWith(HarnessI18n.get(null, HarnessI18nKeys.TASK_NOTICE_HEADER)), text);
            assertTrue(text.contains("<task_id>" + fastId + "</task_id>") && text.contains("<result_note>"), text);
            assertTrue(text.contains("<background_tasks>") && text.contains("<task_id>" + slowId + "</task_id>"), text);
            List<TaskNoticeEvent> noticeEvents = noticeEventsOf(parentEvents);
            assertEquals(1, noticeEvents.size(), "送达时推一个带报告的事件");
            assertEquals(listOf(fastId + "=success", slowId + "=running"), outline(noticeEvents.get(0).getReport()),
                    "报告与通知正文对应");
            assertTrue(noticeEvents.get(0).hasText() == false, "事件没有文本（正文是写给模型的）");

            // 只送一次；已送达的 task_wait 不再返回
            talent.getInterceptor().onReasonStart(trace, new StringBuilder());
            assertEquals(before + 1, trace.getWorkingMemory().getMessages().size());
            assertEquals(1, noticeEventsOf(parentEvents).size(), "没有新送达就不推事件");
            ToolResult waiting = talent.taskWait(null, 100, "s1", null);
            assertFalse(waiting.getContent().contains("<result_status>"), waiting.getContent());
        } finally {
            parentStream.dispose();
        }
    }

    @Test
    public void failedWorkingMemoryAppendDoesNotConsumeTaskResult() throws Throwable {
        HarnessEngine engine = build(engineBuilder(new ConcurrentHashMap<>()).taskCompletionDelivery(TaskCompletionDelivery.QUIET));
        AgentSession parent = engine.getSession("s1");
        String id = startSlowAcrossRound(engine);
        releaseSlow.countDown();
        assertTrue(waitUntil(() -> !engine.getTaskTalent().hasRunningSubtasks(parent)));

        List<Object> events = new CopyOnWriteArrayList<>();
        AtomicReference<FluxSink<?>> sink = new AtomicReference<>();
        Disposable stream = Flux.create(sink::set).subscribe(events::add);
        try {
            ReActTrace trace = traceWithSink(sink.get());
            HarnessFixtures.set(trace, "session", parent);
            IllegalStateException error = new IllegalStateException("working memory unavailable");
            AtomicBoolean failOnce = new AtomicBoolean(true);
            Prompt memory = new PromptImpl() {
                @Override
                public Prompt addMessage(ChatMessage... messages) {
                    if (failOnce.getAndSet(false)) {
                        throw error;
                    }
                    return super.addMessage(messages);
                }
            };
            HarnessFixtures.set(trace, "workingMemory", memory);

            assertSame(error, assertThrows(IllegalStateException.class,
                    () -> engine.getTaskTalent().getInterceptor().onReasonStart(trace, new StringBuilder())));
            assertTrue(memory.isEmpty());
            assertTrue(noticeEventsOf(events).isEmpty());

            engine.getTaskTalent().getInterceptor().onReasonStart(trace, new StringBuilder());
            engine.getTaskTalent().getInterceptor().onReasonStart(trace, new StringBuilder());
            assertEquals(1, memory.size());
            assertTrue(isNotice(memory.getLastMessage()));
            assertTrue(memory.getLastMessage().getContent().contains("<task_id>" + id + "</task_id>"));
            List<TaskNoticeEvent> reports = noticeEventsOf(events);
            assertEquals(1, reports.size());
            assertEquals(listOf(id + "=success"), outline(reports.get(0).getReport()));
        } finally {
            stream.dispose();
        }
    }

    /** 合计超过一次送达的预算：放不下的留到下次（不被单条上限头尾截断、丢掉中间的结果） */
    @Test
    public void waitDefersResultsBeyondBudget() throws Throwable {
        HarnessEngine engine = engine(new ConcurrentHashMap<>());
        TaskTalent talent = engine.getTaskTalent();

        AtomicReference<FluxSink<?>> sinkRef = new AtomicReference<>();
        Disposable parentStream = Flux.create(sinkRef::set).subscribe();
        ReActTrace trace = traceWithSink(sinkRef.get());
        HarnessFixtures.bindTrace(engine.getSession("s1"), trace);

        try {
            String a = idOf(start(talent, trace, "call-a", op(1, "big-task a"), ws.toString()));
            String b = idOf(start(talent, trace, "call-b", op(2, "big-task b"), ws.toString()));
            String c = idOf(start(talent, trace, "call-c", op(3, "big-task c"), ws.toString()));

            ToolResult first = talent.taskWait(null, 10_000, "s1", null);
            String out = first.getContent();
            assertTrue(out.contains("<task_id>" + a + "</task_id>") && out.contains("<task_id>" + b + "</task_id>"), out);
            assertTrue(out.contains(HarnessI18n.get(null, HarnessI18nKeys.TASK_WAIT_MORE)), out);
            assertTrue(out.contains("<task_id>" + c + "</task_id><description>") && out.contains("<status>completed</status>"), out);
            assertEquals(listOf(a + "=success", b + "=success", c + "=completed"), reportOf(first),
                    "已结束但这次放不下的记为 completed");

            ToolResult second = talent.taskWait(null, 10_000, "s1", null);
            assertTrue(second.getContent().contains("<task_id>" + c + "</task_id>"), second.getContent());
            assertFalse(second.getContent().contains(HarnessI18n.get(null, HarnessI18nKeys.TASK_WAIT_MORE)), second.getContent());
        } finally {
            parentStream.dispose();
        }
    }

    @Test
    public void tasksOutliveRoundAndWakeParent() throws Throwable {
        HarnessEngine engine = engine(new ConcurrentHashMap<>());
        AgentSession parent = engine.getSession("s1");
        LinkedBlockingQueue<HarnessInput> notices = new LinkedBlockingQueue<>();
        engine.addProgramDispatcher("test", null, notices::add);
        String id = startSlowAcrossRound(engine);
        assertTrue(notices.isEmpty());
        releaseSlow.countDown();

        HarnessInput input = takeNotice(notices);
        assertTrue(input.isProgram());
        assertTrue(input.getOrigin().channelIs(TaskTalent.SOURCE_TASK_NOTICE));
        assertTrue(input.getText().contains("<task_id>" + id + "</task_id>"));
        List<Object> events = runEvents(engine.handle(input));
        List<TaskNoticeEvent> reports = noticeEventsOf(events);
        assertEquals(1, reports.size());
        assertEquals(listOf(id + "=success"), outline(reports.get(0).getReport()));
        assertTrue(events.indexOf(reports.get(0)) < events.indexOf(events.stream()
                .filter(ReasonStartEvent.class::isInstance).findFirst().get()));
        assertTrue(parent.getMessages().stream().anyMatch(m -> isNotice(m) && m.getContent().contains(id)));
        assertTrue(noticeEventsOf(runEvents(engine.handle(parent, "next-user"))).isEmpty());
    }

    @Test
    public void failureBeforeReasonReturnsClaimWithoutPersistingNotice() throws Throwable {
        AtomicBoolean failOnce = new AtomicBoolean(true);
        HarnessEngine engine = build(engineBuilder(new ConcurrentHashMap<>()).extensionAdd(new HarnessExtension() {
            @Override
            public void onRequestAssemble(HarnessEngine engine, String agentName, boolean isDelegated, ReActOptionsAmend options) {
                options.interceptorAdd(new AbsReActInterceptor() {
                    @Override
                    public void onReasonStart(ReActTrace trace, StringBuilder systemPromptBuf) {
                        if (trace.getOptions().hasDeferredPromptMessages() && failOnce.getAndSet(false)) {
                            throw new IllegalStateException("before first reason");
                        }
                    }
                });
            }
        }));
        AgentSession parent = engine.getSession("s1");
        LinkedBlockingQueue<HarnessInput> notices = new LinkedBlockingQueue<>();
        engine.addProgramDispatcher("test", null, notices::add);
        String id = startSlowAcrossRound(engine);
        releaseSlow.countDown();

        List<Object> events = new ArrayList<>();
        InputOutcome outcome = engine.handle(takeNotice(notices));
        assertEquals(InputOutcome.Kind.TASK, outcome.getKind());
        outcome.stream().doOnNext(events::add).onErrorResume(e -> Flux.empty()).blockLast();
        assertTrue(waitUntil(() -> engine.isIdle(parent)));
        assertFalse(failOnce.get(), "已在首轮推理预处理触发失败");
        assertTrue(noticeEventsOf(events).isEmpty());
        assertTrue(parent.getMessages().stream().noneMatch(m -> m.getContent().contains(id)));
        List<TaskNoticeEvent> reports = noticeEventsOf(runEvents(engine.handle(parent, "recover")));
        assertEquals(1, reports.size());
        assertEquals(listOf(id + "=success"), outline(reports.get(0).getReport()));
    }

    @Test
    public void quietAndUnclaimedOutliveRoundWithoutProgramRun() throws Throwable {
        for (TaskCompletionDelivery mode : TaskCompletionDelivery.values()) {
            HarnessEngine engine = build(engineBuilder(new ConcurrentHashMap<>()).taskCompletionDelivery(mode));
            AgentSession parent = engine.getSession("s1");
            AtomicInteger dispatched = new AtomicInteger();
            if (mode == TaskCompletionDelivery.QUIET) {
                engine.addProgramDispatcher("test", null, in -> dispatched.incrementAndGet());
            }
            runEvents(engine.handle(parent, "seed"));
            String id = startFast(engine, parent, 1);
            engine.getTaskTalent().endRound(parent);
            assertTrue(waitUntil(() -> TaskTalent.STATUS_SUCCESS.equals(taskStatus(engine, id))));
            assertTrue(waitUntil(() -> !engine.getTaskTalent().hasRunningSubtasks(parent)));
            List<TaskNoticeEvent> events = noticeEventsOf(runEvents(engine.handle(parent, "next-user")));
            assertEquals(1, events.size());
            assertEquals(listOf(id + "=success"), outline(events.get(0).getReport()));
            assertEquals(0, dispatched.get());
        }
    }

    @Test
    public void wakeBudgetIsNotResetByProgramRound() throws Throwable {
        HarnessEngine engine = build(engineBuilder(new ConcurrentHashMap<>()).taskMaxConsecutiveWakes(1));
        AgentSession parent = engine.getSession("s1");
        LinkedBlockingQueue<HarnessInput> notices = new LinkedBlockingQueue<>();
        engine.addProgramDispatcher("test", null, notices::add);
        runEvents(engine.handle(parent, "seed"));
        startFast(engine, parent, 1);
        runEvents(engine.handle(takeNotice(notices)));
        runEvents(engine.handle(HarnessInput.ofProgram(parent, "plugin", "goal")));

        String second = startFast(engine, parent, 2);
        assertTrue(waitUntil(() -> TaskTalent.STATUS_SUCCESS.equals(taskStatus(engine, second))));
        assertNull(notices.poll(400, TimeUnit.MILLISECONDS));
        assertEquals(listOf(second + "=success"), outline(noticeEventsOf(runEvents(engine.handle(parent, "real user")))
                .get(0).getReport()));

        String third = startFast(engine, parent, 3);
        assertTrue(takeNotice(notices).getText().contains(third));
    }

    @Test
    public void spentWakeBudgetNotifiesHeldWithoutOpeningRound() throws Throwable {
        HarnessEngine engine = build(engineBuilder(new ConcurrentHashMap<>()).taskMaxConsecutiveWakes(1));
        AgentSession parent = engine.getSession("s1");
        LinkedBlockingQueue<HarnessInput> notices = new LinkedBlockingQueue<>();
        LinkedBlockingQueue<List<String>> held = new LinkedBlockingQueue<>();
        engine.addProgramDispatcher("test", null, new ProgramDispatcher() {
            @Override
            public void dispatch(HarnessInput input) {
                notices.add(input);
            }

            @Override
            public void held(AgentSession session, String channel, List<Map<String, Object>> report) {
                assertEquals("s1", session.getSessionId());
                assertEquals(TaskTalent.SOURCE_TASK_NOTICE, channel);
                held.add(outline(report));
            }
        });
        runEvents(engine.handle(parent, "seed"));
        startFast(engine, parent, 1);
        runEvents(engine.handle(takeNotice(notices)));
        assertNull(held.poll(200, TimeUnit.MILLISECONDS), "尚未用完时不提示");

        // 用完上限：不开轮，只提示结果待送达
        String second = startFast(engine, parent, 2);
        assertEquals(listOf(second + "=success"), held.poll(10, TimeUnit.SECONDS));
        assertNull(notices.poll(300, TimeUnit.MILLISECONDS));

        // 用户输入后送达一次；计数清零后又自动开轮，不再提示
        assertEquals(listOf(second + "=success"), outline(noticeEventsOf(runEvents(engine.handle(parent, "real user")))
                .get(0).getReport()));
        String third = startFast(engine, parent, 3);
        assertTrue(takeNotice(notices).getText().contains(third));
        assertNull(held.poll(200, TimeUnit.MILLISECONDS));
    }

    @Test
    public void quietDeliveryNeverNotifiesHeld() throws Throwable {
        HarnessEngine engine = build(engineBuilder(new ConcurrentHashMap<>())
                .taskCompletionDelivery(TaskCompletionDelivery.QUIET).taskMaxConsecutiveWakes(1));
        AgentSession parent = engine.getSession("s1");
        LinkedBlockingQueue<Object> calls = new LinkedBlockingQueue<>();
        engine.addProgramDispatcher("test", null, new ProgramDispatcher() {
            @Override
            public void dispatch(HarnessInput input) {
                calls.add(input);
            }

            @Override
            public void held(AgentSession session, String channel, List<Map<String, Object>> report) {
                calls.add(report);
            }
        });
        runEvents(engine.handle(parent, "seed"));
        String id = startFast(engine, parent, 1);
        assertTrue(waitUntil(() -> TaskTalent.STATUS_SUCCESS.equals(taskStatus(engine, id))));
        assertNull(calls.poll(400, TimeUnit.MILLISECONDS), "QUIET 是宿主主动选择，不提示也不开轮");
    }

    @Test
    public void wakeBudgetCanBeChangedAtRuntimeAndCountsWhileUnlimited() throws Throwable {
        // 缺省不限：连续两次通知轮都会开启，且不限时也记录连续次数
        HarnessEngine engine = engine(new ConcurrentHashMap<>());
        assertEquals(0, engine.getTaskTalent().getMaxConsecutiveWakes());
        AgentSession parent = engine.getSession("s1");
        LinkedBlockingQueue<HarnessInput> notices = new LinkedBlockingQueue<>();
        engine.addProgramDispatcher("test", null, notices::add);
        runEvents(engine.handle(parent, "seed"));
        startFast(engine, parent, 1);
        runEvents(engine.handle(takeNotice(notices)));
        startFast(engine, parent, 2);
        runEvents(engine.handle(takeNotice(notices)));

        // 运行期改为 2：已连续开过 2 轮，下一条结果不再自动开轮，留给用户轮
        engine.setTaskMaxConsecutiveWakes(2);
        assertEquals(2, engine.getTaskTalent().getMaxConsecutiveWakes());
        String third = startFast(engine, parent, 3);
        assertTrue(waitUntil(() -> TaskTalent.STATUS_SUCCESS.equals(taskStatus(engine, third))));
        assertNull(notices.poll(400, TimeUnit.MILLISECONDS));
        assertEquals(listOf(third + "=success"), outline(noticeEventsOf(runEvents(engine.handle(parent, "real user")))
                .get(0).getReport()));

        // 用户输入清零后恢复自动开轮；再改回 0 也不受限
        String fourth = startFast(engine, parent, 4);
        assertTrue(takeNotice(notices).getText().contains(fourth));
        engine.setTaskMaxConsecutiveWakes(0);
        engine.setTaskMaxConsecutiveWakes(null);
        assertEquals(0, engine.getTaskTalent().getMaxConsecutiveWakes());
        assertThrows(IllegalArgumentException.class, () -> engine.setTaskMaxConsecutiveWakes(-1));
    }

    @Test
    public void remainingBatchIsDispatchedWithoutAnotherTaskCompletion() throws Throwable {
        HarnessEngine engine = engine(new ConcurrentHashMap<>());
        AgentSession parent = engine.getSession("s1");
        LinkedBlockingQueue<HarnessInput> notices = new LinkedBlockingQueue<>();
        engine.addProgramDispatcher("test", null, notices::add);
        runEvents(engine.handle(parent, "seed"));
        ReActTrace trace = currentTrace(engine, parent);
        InputOutcome hold = engine.handle(parent, "hold");
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            ids.add(idOf(start(engine.getTaskTalent(), trace, "call-" + i, op(i, "big-task"), ws.toString())));
        }
        assertTrue(waitUntil(() -> ids.stream().allMatch(id -> TaskTalent.STATUS_SUCCESS.equals(taskStatus(engine, id)))));
        assertTrue(waitUntil(() -> !engine.getTaskTalent().hasRunningSubtasks(parent)));
        assertTrue(notices.isEmpty());
        hold.discard();

        List<TaskNoticeEvent> first = noticeEventsOf(runEvents(engine.handle(takeNotice(notices))));
        assertEquals(1, first.size());
        assertEquals(listOf(ids.get(0) + "=success", ids.get(1) + "=success", ids.get(2) + "=completed"),
                outline(first.get(0).getReport()));
        List<TaskNoticeEvent> second = noticeEventsOf(runEvents(engine.handle(takeNotice(notices))));
        assertEquals(1, second.size());
        assertEquals(listOf(ids.get(2) + "=success"), outline(second.get(0).getReport()));
    }

    @Test
    public void stopAfterNoticeIsPersistedDoesNotDeliverItsResultAgain() throws Throwable {
        Map<String, AgentSession> sessions = new ConcurrentHashMap<>();
        HarnessEngine engine = engine(sessions);
        AtomicBoolean stoppedInAppend = new AtomicBoolean();
        AgentSession parent = new InMemoryAgentSession("s1") {
            @Override
            public void addMessage(Collection<? extends ChatMessage> messages) {
                super.addMessage(messages);
                // 精确在历史写入之后、通知领取结算之前推进停止代数。
                if (messages.stream().anyMatch(TaskTalentBackgroundTest::isNotice)
                        && stoppedInAppend.compareAndSet(false, true)) {
                    engine.interrupt(this, InterruptMode.INTERRUPT_ALL);
                }
            }
        };
        sessions.put("s1", parent);
        LinkedBlockingQueue<HarnessInput> notices = new LinkedBlockingQueue<>();
        engine.addProgramDispatcher("test", null, notices::add);
        String id = startSlowAcrossRound(engine);
        releaseSlow.countDown();

        InputOutcome outcome = engine.handle(takeNotice(notices));
        List<Object> events = runEvents(outcome);
        assertTrue(stoppedInAppend.get());
        assertTrue(events.stream().noneMatch(ReasonStartEvent.class::isInstance));
        assertTrue(waitUntil(() -> engine.isIdle(parent)));
        assertEquals(1, parent.getMessages().stream().filter(m -> isNotice(m) && m.getContent().contains(id)).count());
        assertTrue(noticeEventsOf(runEvents(engine.handle(parent, "next-user"))).isEmpty(),
                "已写入历史的结果不能再次自动送达");
        assertTrue(notices.isEmpty());
    }

    @Test
    public void stopBeforeOpeningNoticeReturnsClaimToNextUser() throws Throwable {
        HarnessEngine engine = engine(new ConcurrentHashMap<>());
        AgentSession parent = engine.getSession("s1");
        LinkedBlockingQueue<HarnessInput> notices = new LinkedBlockingQueue<>();
        engine.addProgramDispatcher("test", null, notices::add);
        runEvents(engine.handle(parent, "seed"));
        String id = startFast(engine, parent, 1);
        InputOutcome stopped = engine.handle(takeNotice(notices));
        assertEquals(InputOutcome.Kind.TASK, stopped.getKind());
        engine.interrupt(parent, InterruptMode.INTERRUPT_ALL);
        assertTrue(stopped.stream().collectList().block().isEmpty());
        assertTrue(notices.isEmpty());
        List<TaskNoticeEvent> reports = noticeEventsOf(runEvents(engine.handle(parent, "next-user")));
        assertEquals(1, reports.size());
        assertEquals(listOf(id + "=success"), outline(reports.get(0).getReport()));
    }

    /**
     * S6 子场景：同一父会话的 8 个真实后台 HTTP 任务跨轮完成，验证排队合并与一次通知。
     * 再用 4 成功/4 HTTP 失败和超预算结果，按 ID 对账事件、父会话历史、下一用户轮工作记忆和子会话终态。
     * 不覆盖多会话密集输入、goal 节拍或运行中 stop。
     */
    @Test
    @Tag("stress")
    @Timeout(90)
    public void s6CoalescesCrossRoundTaskResultsAndUserDrainsRemainder() throws Throwable {
        verifyStressBatch(false);
        verifyStressBatch(true);
    }

    private void verifyStressBatch(boolean mixed) throws Throwable {
        int count = 8;
        CountDownLatch release = new CountDownLatch(1);
        // 串行执行假模型请求，压测的是同一占位窗口内的批量完成投递，而非模型吞吐量。
        ExecutorService children = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>()) {
            @Override
            protected void beforeExecute(Thread thread, Runnable worker) {
                try {
                    assertTrue(release.await(20, TimeUnit.SECONDS), "父轮结束后才执行子任务");
                } catch (InterruptedException e) {
                    thread.interrupt();
                    throw new AssertionError(e);
                }
            }
        };
        Map<String, String> expected = new LinkedHashMap<>();
        AtomicBoolean launch = new AtomicBoolean(true);
        InputOutcome hold = null;
        try {
            HarnessEngine engine = build(engineBuilder(new ConcurrentHashMap<>())
                    .subagentDefaultConcurrency(1).taskExecutor(children).taskMaxConsecutiveWakes(1)
                    .extensionAdd(new HarnessExtension() {
                        @Override
                        public void onRequestAssemble(HarnessEngine engine, String agentName, boolean isDelegated, ReActOptionsAmend options) {
                            if (!isDelegated) {
                                options.interceptorAdd(new AbsReActInterceptor() {
                                    @Override
                                    public void onReasonStart(ReActTrace trace, StringBuilder systemPromptBuf) {
                                        if (!launch.getAndSet(false)) {
                                            return;
                                        }
                                        for (int i = 0; i < count; i++) {
                                            boolean failed = mixed && i >= count / 2;
                                            String prompt = "s6-child-" + i + (failed ? " fail-task" : mixed ? " big-task" : "");
                                            ToolResult started = start(engine.getTaskTalent(), trace, "call-s6-" + i,
                                                    op(i, prompt), ws.toString());
                                            assertFalse(started.isError(), started.getContent());
                                            assertNull(expected.put(idOf(started), failed ? "failure/http" : "success"));
                                        }
                                    }
                                });
                            }
                        }
                    }));
            AgentSession parent = engine.getSession("s1");
            TaskTalent talent = engine.getTaskTalent();
            LinkedBlockingQueue<HarnessInput> notices = new LinkedBlockingQueue<>();
            engine.addProgramDispatcher("test", null, notices::add);

            assertTrue(noticeEventsOf(runEvents(engine.handle(parent, "s6-parent"))).isEmpty());
            assertEquals(count, expected.size());
            assertTrue(expected.keySet().stream().allMatch(id -> taskStatus(engine, id) == null), "父轮结束前 worker 未执行");
            assertTrue(notices.isEmpty());
            // 父轮已经结束；冷请求只占受理位，不推理、不消费刚完成的任务结果。
            hold = engine.handle(parent, "s6-hold");
            assertEquals(InputOutcome.Kind.TASK, hold.getKind());
            release.countDown();
            children.shutdown();
            assertTrue(children.awaitTermination(10, TimeUnit.SECONDS), "应等到所有子任务及其通知投递回调退出");
            assertFalse(talent.hasRunningSubtasks(parent));
            assertTrue(notices.isEmpty(), "占位期间不能派发通知");
            Object inbox = HarnessFixtures.get(engine, "programInbox");
            Object box = ((Map<?, ?>) HarnessFixtures.get(inbox, "boxes")).get(parent.getSessionId());
            assertNotNull(box);
            synchronized (parent.attrs()) {
                assertEquals(1, ((Collection<?>) HarnessFixtures.get(box, "queue")).size(), "同会话完成投递只排一个条目");
            }
            hold.discard();
            hold = null;

            HarnessInput notice = takeNotice(notices);
            assertSame(parent, notice.getSession());
            assertTrue(notice.isProgram());
            assertTrue(notice.getOrigin().channelIs(TaskTalent.SOURCE_TASK_NOTICE));
            List<String> done = new ArrayList<>();
            expected.forEach((id, status) -> done.add(id + "=" + status));
            int firstSize = mixed ? 2 : count; // 两个 10K 结果能放进首批，第三个不行
            List<String> first = new ArrayList<>(done.subList(0, firstSize));
            List<String> ids = new ArrayList<>(expected.keySet());
            ids.subList(firstSize, count).forEach(id -> first.add(id + "=completed"));
            assertStressReport(runEvents(engine.handle(notice)), first);

            String nextUser = "s6-next-user";
            List<Object> nextEvents = runEvents(engine.handle(parent, nextUser));
            if (mixed) {
                assertStressReport(nextEvents, done.subList(firstSize, count));
            } else {
                assertTrue(noticeEventsOf(nextEvents).isEmpty(), "已送达的结果不应再次通知");
            }
            assertTrue(engine.isIdle(parent));
            assertTrue(notices.isEmpty(), "不应再开一个程序通知轮");

            List<ChatMessage> messages = parent.getMessages();
            List<ChatMessage> saved = messages.stream().filter(TaskTalentBackgroundTest::isNotice).collect(Collectors.toList());
            assertEquals(1, saved.size(), "程序通知作为一条用户消息落盘");
            assertEquals(notice.getText(), saved.get(0).getContent());
            int userIndex = messages.stream().map(ChatMessage::getContent).collect(Collectors.toList()).indexOf(nextUser);
            assertTrue(userIndex > messages.indexOf(saved.get(0)), "程序通知应在下一用户输入之前落盘");
            assertStressResults(saved.get(0), ids.subList(0, firstSize), expected, engine, mixed);
            if (mixed) {
                // 轮内通知写入工作记忆，不是新的会话历史消息。
                ReasonStartEvent reason = (ReasonStartEvent) nextEvents.stream()
                        .filter(ReasonStartEvent.class::isInstance).findFirst().get();
                List<ChatMessage> working = reason.getTrace().getWorkingMemory().getMessages();
                int inputIndex = working.stream().map(ChatMessage::getContent).collect(Collectors.toList()).indexOf(nextUser);
                assertTrue(inputIndex >= 0);
                List<ChatMessage> remaining = working.subList(inputIndex + 1, working.size()).stream()
                        .filter(TaskTalentBackgroundTest::isNotice).collect(Collectors.toList());
                assertEquals(1, remaining.size());
                assertStressResults(remaining.get(0), ids.subList(firstSize, count), expected, engine, true);
            }
            ToolResult empty = talent.taskWait(null, 1000, "s1", null);
            assertFalse(empty.isError(), empty.getContent());
            assertTrue(empty.getContent().startsWith("WARNING: "), empty.getContent());
            assertNull(reportOf(empty), "没有未送达的任务");
        } finally {
            release.countDown();
            if (hold != null) {
                hold.discard();
            }
            children.shutdownNow();
            assertTrue(children.awaitTermination(10, TimeUnit.SECONDS), "子任务执行器应退出");
        }
    }

    private static void assertStressReport(List<Object> events, List<String> expected) {
        List<TaskNoticeEvent> reports = noticeEventsOf(events);
        assertEquals(1, reports.size());
        TaskNoticeEvent report = reports.get(0);
        assertEquals(expected, outline(report.getReport()));
        assertFalse(report.hasText());
        Object reason = events.stream().filter(ReasonStartEvent.class::isInstance).findFirst().orElse(null);
        assertNotNull(reason);
        assertTrue(events.indexOf(report) < events.indexOf(reason));
    }

    private static void assertStressResults(ChatMessage message, List<String> ids, Map<String, String> expected,
                                            HarnessEngine engine, boolean mixed) {
        Matcher blocks = Pattern.compile("<task_result>.*?</task_result>", Pattern.DOTALL).matcher(message.getContent());
        for (String id : ids) {
            assertTrue(blocks.find(), "缺少任务结果: " + id);
            String block = blocks.group();
            boolean failed = expected.get(id).startsWith("failure/");
            assertTrue(block.contains("<task_id>" + id + "</task_id>"), block);
            assertEquals(failed ? TaskTalent.STATUS_FAILURE : TaskTalent.STATUS_SUCCESS, taskStatus(engine, id), id);
            Map<?, ?> meta = engine.getSession(id, "s1", false).getContext().getAs(TaskTalent.META_SUBTASK);
            assertEquals(failed ? "http" : null, meta.get("failureKind"), id);
            assertTrue(block.contains(failed ? "<result_status>failure</result_status>" : "<result_status>success</result_status>"), id);
            if (failed) {
                assertTrue(block.contains("<failure_kind>http</failure_kind>") && block.contains("<![CDATA[ERROR: "), id);
            } else {
                String content = mixed ? HarnessFixtures.repeat('x', 10_000) : "done";
                assertTrue(block.contains("<result_content><![CDATA[" + content + "]]></result_content>"), id);
            }
        }
        assertFalse(blocks.find(), "通知不应有额外或重复结果");
    }

    private String startFast(HarnessEngine engine, AgentSession parent, int n) throws Throwable {
        return idOf(start(engine.getTaskTalent(), currentTrace(engine, parent), "call-" + n, op(n, "fast"), ws.toString()));
    }

    private static Object taskStatus(HarnessEngine engine, String id) {
        AgentSession child = engine.getSession(id, "s1", false);
        Map<?, ?> meta = child == null ? null : child.getContext().getAs(TaskTalent.META_SUBTASK);
        return meta == null ? null : meta.get("status");
    }

    private String startSlowAcrossRound(HarnessEngine engine) throws Throwable {
        AgentSession parent = engine.getSession("s1");
        TaskTalent talent = engine.getTaskTalent();
        runEvents(engine.handle(parent, "seed"));
        ToolResult started = start(talent, currentTrace(engine, parent), "call-slow", op(1, "slow-task"), ws.toString());
        assertTrue(started.getContent().contains(HarnessI18n.get(null, HarnessI18nKeys.TASK_START_ROUND_END_CONTINUE)));
        assertTrue(slowArrived.await(10, TimeUnit.SECONDS));
        talent.endRound(parent);
        return idOf(started);
    }



    private static ReActTrace currentTrace(HarnessEngine engine, AgentSession parent) {
        ReActTrace trace = engine.getMainAgent().getTrace(parent);
        assertNotNull(trace);
        HarnessFixtures.bindTrace(parent, trace);
        return trace;
    }

    private static HarnessInput takeNotice(LinkedBlockingQueue<HarnessInput> notices) throws InterruptedException {
        HarnessInput input = notices.poll(10, TimeUnit.SECONDS);
        assertNotNull(input, "任务完成后应派发通知");
        return input;
    }

    private static List<Object> runEvents(InputOutcome outcome) throws InterruptedException {
        assertEquals(InputOutcome.Kind.TASK, outcome.getKind());
        List<Object> events = new ArrayList<>();
        CountDownLatch ended = new CountDownLatch(1);
        assertTrue(outcome.afterRun(ended::countDown));
        outcome.stream().doOnNext(events::add).blockLast();
        assertTrue(ended.await(10, TimeUnit.SECONDS));
        return events;
    }

    /** 本轮结束后用户按停止：后台任务随之停下，不唤醒（不能自己开一轮来报「已取消」） */
    @Test
    public void userStopAfterRoundStopsTasksWithoutWake() throws Throwable {
        HarnessEngine engine = engine(new ConcurrentHashMap<>());
        TaskTalent talent = engine.getTaskTalent();
        AtomicInteger calls = new AtomicInteger();
        engine.addProgramDispatcher("test", null, input -> calls.incrementAndGet());

        AtomicReference<FluxSink<?>> sinkRef = new AtomicReference<>();
        Disposable parentStream = Flux.create(sinkRef::set).subscribe();
        ReActTrace trace = traceWithSink(sinkRef.get());
        AgentSession parent = engine.getSession("s1");
        HarnessFixtures.bindTrace(parent, trace);
        HarnessFixtures.set(trace, "session", parent);

        try {
            String slowId = idOf(start(talent, trace, "call-slow", op(1, "slow-task"), ws.toString()));
            assertTrue(slowArrived.await(10, TimeUnit.SECONDS), "慢任务应已发出模型请求");
            talent.getInterceptor().onAgentEnd(trace);

            SessionRuns.cancelAll(parent);
            Map<String, String> running = runningOf(talent);
            assertTrue(waitUntil(() -> running.containsKey(slowId) == false), "子任务应已停下");
            Thread.sleep(300);
            assertEquals(0, calls.get(), "用户停止后不应唤醒");
        } finally {
            parentStream.dispose();
        }
    }

    /**
     * 任务跨轮存活时 /clear：会话空闲但仍有后台任务在跑，清空前停掉它们并等子代理退出（否则退出时会把刚删掉的子会话写回来），
     * 结束后不再唤醒（不把结果送进刚清空的对话）；上一轮的执行轨迹一并清掉（否则宿主回放会把它挂到清空后的对话上）。
     */
    @Test
    public void clearStopsBackgroundTasksWithoutWake() throws Throwable {
        HarnessEngine engine = engine(new ConcurrentHashMap<>());
        TaskTalent talent = engine.getTaskTalent();
        AtomicInteger calls = new AtomicInteger();
        engine.addProgramDispatcher("test", null, input -> calls.incrementAndGet());

        AtomicReference<FluxSink<?>> sinkRef = new AtomicReference<>();
        Disposable parentStream = Flux.create(sinkRef::set).subscribe();
        ReActTrace trace = traceWithSink(sinkRef.get());
        AgentSession parent = engine.getSession("s1");
        HarnessFixtures.bindTrace(parent, trace);
        HarnessFixtures.set(trace, "session", parent);

        try {
            String slowId = idOf(start(talent, trace, "call-slow", op(1, "slow-task"), ws.toString()));
            assertTrue(slowArrived.await(10, TimeUnit.SECONDS), "慢任务应已发出模型请求");
            talent.getInterceptor().onAgentEnd(trace);
            assertTrue(talent.taskWait(slowId, 100, "s1", null).getContent().contains("<status>running</status>"),
                    "本轮结束后任务仍在跑");

            BufferedCommandOutput out = new BufferedCommandOutput();
            new ClearCommand().execute(engine,
                    CommandInput.of(engine, HarnessInput.of(parent, "/clear"), ParsedCommand.parse("/clear")), out);

            assertFalse(runningOf(talent).containsKey(slowId), "/clear 返回时子代理应已退出（已落完子会话）");
            assertNull(TraceUtil.getCurrentTrace(parent), "上一轮的执行轨迹应已清掉");
            Thread.sleep(300);
            assertEquals(0, calls.get(), "/clear 后不应唤醒");
            assertTrue(talent.taskWait(null, null, "s1", null).getContent().startsWith("WARNING: "), "队列已清空");
        } finally {
            parentStream.dispose();
        }
    }

    /** 完成通知：user 角色、来源为 task_notification */
    private static boolean isNotice(ChatMessage message) {
        return message instanceof UserMessage
                && TaskTalent.SOURCE_TASK_NOTICE.equals(message.getMetadataAs("source"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> runningOf(TaskTalent talent) throws Throwable {
        return (Map<String, String>) HarnessFixtures.get(talent, "runningTasks");
    }

    /** 父轨迹挂一个可随时取消的流 sink（模拟用户按停止） */
    private static ReActTrace traceWithSink(FluxSink<?> sink) throws Throwable {
        ReActTrace trace = HarnessFixtures.trace(null, false);
        HarnessFixtures.invoke(trace.getOptions(), "setStreamSink", new Class<?>[]{FluxSink.class}, sink);
        return trace;
    }

    private static boolean waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20);
        }
        return false;
    }
}
