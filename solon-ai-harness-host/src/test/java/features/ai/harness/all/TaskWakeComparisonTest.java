package features.ai.harness.all;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.agent.ToolName;
import org.noear.solon.ai.harness.host.HarnessHost;
import org.noear.solon.ai.harness.host.HostInput;
import org.noear.solon.ai.harness.host.HostRun;
import org.noear.solon.ai.harness.host.HostSink;
import org.noear.solon.ai.harness.host.RunOutcome;
import org.noear.solon.ai.harness.host.SubmitResult;
import org.noear.solon.ai.harness.input.HarnessInput;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * §5.4 T1–T4 新旧对照：同一份源码分别在迁移前提交（TaskWakeHandler + HarnessHost.wakeForTasks）与 ProgramInbox
 * 两棵源码树上运行，只用两边共有的 HarnessEngine / HarnessHost 公开接口；新路径专有的配置用反射设置（旧版没有则跳过）。
 *
 * <p>本地 HTTP 模型替身按请求内容脚本化应答；结果打印为 {@code T? key=value} 行，由测评脚本汇总。</p>
 */
@Tag("perf")
@EnabledIfSystemProperty(named = "programInbox.perf", matches = "true")
class TaskWakeComparisonTest {
    private static final String CHILD = "CHILD_TASK_7f3a";
    private static final String CHILD_RESULT = "CHILD_RESULT_OK";
    private static final String NOTICE_CHANNEL = "task_notification";
    private static final Pattern TASK_ID = Pattern.compile("task-[0-9a-f]{32}");
    private static final Pattern CHILD_DELAY = Pattern.compile(CHILD + " delay=(\\d+)");

    @TempDir
    Path tmp;

    private final Map<String, AgentSession> sessions = new ConcurrentHashMap<>();

    // ==================== 场景 ====================

    @Test
    void t1IdleSingleTaskCompletion() throws Exception {
        Scenario s = new Scenario("t1", body -> {
            if (isChild(body)) return childReply(body);
            if (lastRole(body).equals("tool")) return text("parent done");
            if (lastUserContains(body, "T1 start")) return toolCalls(taskStart("t1-a", 300));
            return text("noticed"); // 通知轮
        });
        s.run(host -> host.submit("t", "t1", HarnessInput.of("T1 start")), 6_000);
        s.print("T1");
    }

    @Test
    void t2BusyTasksCollectedInRound() throws Exception {
        Scenario s = new Scenario("t2", body -> {
            if (isChild(body)) return childReply(body);
            if (lastRole(body).equals("tool")) {
                // 已有 task_wait 的工具结果消息（请求的工具定义里也有 task_wait，不能只看名字）
                if (body.contains("\"role\":\"tool\",\"name\":\"task_wait\"")) return text("parent done");
                List<String> calls = new ArrayList<>();
                for (String id : taskIds(body)) {
                    calls.add(call("task_wait", "{\\\"task_id\\\":\\\"" + id + "\\\"}"));
                }
                return toolCalls(calls.toArray(new String[0]));
            }
            if (lastUserContains(body, "T2 start")) {
                return toolCalls(taskStart("t2-a", 200), taskStart("t2-b", 250), taskStart("t2-c", 300));
            }
            return text("noticed");
        });
        s.run(host -> host.submit("t", "t2", HarnessInput.of("T2 start")), 6_000);
        s.print("T2");
    }

    @Test
    void t3SelfExcitingNoticeRounds() throws Exception {
        Scenario s = new Scenario("t3", body -> {
            if (isChild(body)) return childReply(body);
            if (lastRole(body).equals("tool")) return text("ok");
            // 用户轮和每个通知轮都再启动一个后台任务
            return toolCalls(taskStart("t3", 100));
        });
        s.maxConsecutiveWakes = 3;
        s.noticeCap = 30;
        s.run(host -> host.submit("t", "t3", HarnessInput.of("T3 start")), 15_000);
        s.print("T3");
    }

    @Test
    void t4SlowHostWrapBlockingTime() throws Exception {
        Scenario s = new Scenario("t4w", body -> {
            if (isChild(body)) return childReply(body);
            if (lastRole(body).equals("tool")) return text("parent done");
            if (lastUserContains(body, "T4 start")) return toolCalls(taskStart("t4-a", 300));
            return text("noticed");
        });
        // 宿主为每轮套租户上下文：耗时 2 s（如远程鉴权 / 慢执行器）
        s.wrapDelayMs = 2_000;
        s.run(host -> host.submit("t", "t4w", HarnessInput.of("T4 start")), 10_000);
        s.print("T4wrap");
    }

    @Test
    void t4CompletionWhileUserInputIsBeingAdmitted() throws Exception {
        Scenario s = new Scenario("t4a", body -> {
            if (isChild(body)) return childReply(body);
            if (lastRole(body).equals("tool")) return text("parent done");
            if (lastUserContains(body, "T4 start")) return toolCalls(taskStart("t4-b", 1_500));
            return text("ack");
        });
        // 子任务约 1.5 s 后完成；此时用户第二条输入正在受理，宿主 admitted 回调耗时 3 s
        s.slowAdmitText = "T4 user";
        s.slowAdmitMs = 3_000;
        s.run(host -> {
            SubmitResult first = host.submit("t", "t4a", HarnessInput.of("T4 start"));
            if (first.getRun() != null) {
                first.getRun().await(Duration.ofSeconds(15));
            }
            sleep(1_000);
            return host.submit("t", "t4a", HarnessInput.of("T4 user"));
        }, 10_000);
        s.print("T4admit");
    }

    // ==================== 场景执行 ====================

    private final class Scenario {
        final String name;
        final Function<String, String> script;
        int maxConsecutiveWakes;
        int noticeCap = Integer.MAX_VALUE;
        long wrapDelayMs;
        String slowAdmitText;
        long slowAdmitMs;

        final AtomicInteger requests = new AtomicInteger();
        final List<String> trail = new CopyOnWriteArrayList<>();
        final AtomicInteger childRequests = new AtomicInteger();
        final List<String> finishedChannels = new CopyOnWriteArrayList<>();
        final AtomicInteger noticeRounds = new AtomicInteger();
        final AtomicBoolean capped = new AtomicBoolean();
        long maxBlockedMs;
        String blockedFrame = "";
        boolean limitApplied;

        Scenario(String name, Function<String, String> script) {
            this.name = name;
            this.script = script;
        }

        void run(HostAction action, long observeMs) throws Exception {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext("/v1/chat/completions", ex -> serve(ex));
            server.start();
            HarnessEngine engine = null;
            BlockSampler sampler = new BlockSampler();
            try {
                ChatConfig model = new ChatConfig();
                model.setName("fake");
                model.setModel("fake");
                model.setApiKey("test");
                model.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
                HarnessEngine.Builder builder = HarnessEngine.of(Files.createDirectories(tmp.resolve(name + "-ws")).toString(),
                                Files.createDirectories(tmp.resolve(name + "-home")).toString())
                        .sessionProvider((id, parentId, create) -> create
                                ? sessions.computeIfAbsent(id, InMemoryAgentSession::of) : sessions.get(id))
                        .modelAdd(model).defaultModel("fake").toolsAdd(ToolName.TOOL_TASK);
                if (maxConsecutiveWakes > 0) {
                    limitApplied = invokeIfPresent(builder, "taskMaxConsecutiveWakes", maxConsecutiveWakes);
                }
                engine = builder.build();
                HarnessEngine active = engine;
                HostSink sink = new HostSink() {
                    @Override
                    public void admitted(HostInput input) {
                        if (slowAdmitText != null && slowAdmitText.equals(input.getText())) {
                            sleep(slowAdmitMs);
                        }
                    }

                    @Override
                    public void runFinished(HostRun run, RunOutcome outcome) {
                        String channel = run.getInput().getOrigin() == null ? null : run.getInput().getOrigin().getChannel();
                        finishedChannels.add(String.valueOf(channel));
                        if (NOTICE_CHANNEL.equals(channel) && noticeRounds.incrementAndGet() >= noticeCap) {
                            capped.set(true);
                        }
                    }
                };
                HarnessHost.Builder hb = HarnessHost.builder().engines(k -> active).sink(sink);
                if (wrapDelayMs > 0) {
                    hb.wrap((tenant, r) -> () -> {
                        sleep(wrapDelayMs);
                        r.run();
                    });
                }
                HarnessHost host = hb.build();
                host.openSession("t", name, null);
                sampler.start();
                action.run(host);
                long deadline = System.currentTimeMillis() + observeMs;
                while (System.currentTimeMillis() < deadline && capped.get() == false) {
                    Thread.sleep(50);
                }
                sampler.stop();
                maxBlockedMs = sampler.maxBlockedMs;
                blockedFrame = sampler.frame;
            } finally {
                sampler.stop();
                if (engine != null) {
                    engine.shutdown();
                }
                server.stop(0);
            }
        }

        private void serve(HttpExchange ex) throws IOException {
            try {
                String body = readBody(ex.getRequestBody());
                requests.incrementAndGet();
                String last = lastMessage(body);
                trail.add(lastRole(body) + ":" + last.substring(0, Math.min(160, last.length())).replace('\n', ' '));
                if (isChild(body)) {
                    childRequests.incrementAndGet();
                }
                String reply = capped.get() ? text("stop") : script.apply(body);
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                ex.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(bytes);
                }
            } finally {
                ex.close();
            }
        }

        void print(String tag) {
            Map<String, Integer> byChannel = new HashMap<>();
            for (String c : finishedChannels) {
                byChannel.merge(c, 1, Integer::sum);
            }
            if (Boolean.getBoolean("programInbox.trail")) {
                for (String t : trail) {
                    System.out.println(tag + " trail " + t);
                }
                System.out.println(tag + " finished " + finishedChannels);
            }
            System.out.printf("%s path=%s limitApplied=%s rounds=%s noticeRounds=%d modelRequests=%d childRequests=%d "
                            + "capped=%s maxBlockedMs=%d blockedFrame=%s%n",
                    tag, hasClass("org.noear.solon.ai.harness.agent.TaskWakeHandler") ? "old" : "new", limitApplied,
                    byChannel, noticeRounds.get(), requests.get(), childRequests.get(), capped.get(), maxBlockedMs, blockedFrame);
        }
    }

    private interface HostAction {
        SubmitResult run(HarnessHost host) throws Exception;
    }

    /** 采样所有线程：调用栈处于「后台结果交付 → 宿主受理」路径上的连续最长时间（旧：等宿主受理；新：只入队） */
    private static final class BlockSampler implements Runnable {
        private static final Set<String> FRAMES = new LinkedHashSet<>(Arrays.asList(
                "wakeForTasks", "wakeIfIdle", "offerNotice", "submitProgram"));
        private volatile boolean running;
        private Thread thread;
        volatile long maxBlockedMs;
        volatile String frame = "";

        void start() {
            running = true;
            thread = new Thread(this, "t4-block-sampler");
            thread.setDaemon(true);
            thread.start();
        }

        void stop() {
            running = false;
            if (thread != null) {
                try {
                    thread.join(2_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public void run() {
            Map<Thread, Long> since = new HashMap<>();
            while (running) {
                long now = System.nanoTime();
                Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
                for (Map.Entry<Thread, StackTraceElement[]> e : all.entrySet()) {
                    String hit = null;
                    for (StackTraceElement el : e.getValue()) {
                        if (FRAMES.contains(el.getMethodName())) {
                            hit = el.getClassName().substring(el.getClassName().lastIndexOf('.') + 1) + "." + el.getMethodName();
                            break;
                        }
                    }
                    if (hit != null) {
                        Long start = since.putIfAbsent(e.getKey(), now);
                        long blocked = (now - (start == null ? now : start)) / 1_000_000;
                        if (blocked > maxBlockedMs) {
                            maxBlockedMs = blocked;
                            frame = e.getKey().getName() + ":" + hit;
                        }
                    } else {
                        since.remove(e.getKey());
                    }
                }
                sleep(5);
            }
        }
    }

    // ==================== 脚本工具 ====================

    private static boolean isChild(String body) {
        return lastRole(body).equals("user") && lastMessage(body).contains(CHILD);
    }

    private static String childReply(String body) {
        Matcher m = CHILD_DELAY.matcher(lastMessage(body));
        if (m.find()) {
            sleep(Long.parseLong(m.group(1)));
        }
        return text(CHILD_RESULT);
    }

    private static String lastMessage(String body) {
        int i = body.lastIndexOf("\"role\":\"");
        return i < 0 ? "" : body.substring(i);
    }

    private static String lastRole(String body) {
        String last = lastMessage(body);
        if (last.isEmpty()) return "";
        int start = "\"role\":\"".length();
        return last.substring(start, last.indexOf('"', start));
    }

    private static boolean lastUserContains(String body, String marker) {
        return lastRole(body).equals("user") && lastMessage(body).contains(marker);
    }

    private static List<String> taskIds(String body) {
        Set<String> ids = new LinkedHashSet<>();
        Matcher m = TASK_ID.matcher(body);
        while (m.find()) {
            ids.add(m.group());
        }
        return new ArrayList<>(ids);
    }

    private static String taskStart(String description, long delayMs) {
        return call("task_start", "{\\\"agent_name\\\":\\\"general\\\",\\\"description\\\":\\\"" + description
                + "\\\",\\\"prompt\\\":\\\"" + CHILD + " delay=" + delayMs + "\\\"}");
    }

    private static final AtomicInteger CALL_SEQ = new AtomicInteger();

    private static String call(String name, String escapedArgs) {
        return name + "\u0000" + escapedArgs;
    }

    private static String toolCalls(String... calls) {
        StringBuilder chunks = new StringBuilder();
        for (int i = 0; i < calls.length; i++) {
            String[] parts = calls[i].split("\u0000", 2);
            chunks.append("data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"fake\",\"choices\":[{\"index\":0,"
                    + "\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":").append(i)
                    .append(",\"id\":\"call-").append(CALL_SEQ.incrementAndGet())
                    .append("\",\"type\":\"function\",\"function\":{\"name\":\"").append(parts[0])
                    .append("\",\"arguments\":\"").append(parts[1]).append("\"}}]},\"finish_reason\":null}]}\n\n");
        }
        chunks.append("data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"fake\",\"choices\":[{\"index\":0,"
                + "\"delta\":{},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2,\"total_tokens\":12}}\n\n");
        chunks.append("data: [DONE]\n\n");
        return chunks.toString();
    }

    private static String text(String content) {
        return "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"fake\",\"choices\":[{\"index\":0,"
                + "\"delta\":{\"role\":\"assistant\",\"content\":\"" + content + "\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"fake\",\"choices\":[{\"index\":0,"
                + "\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2,\"total_tokens\":12}}\n\n"
                + "data: [DONE]\n\n";
    }

    private static boolean invokeIfPresent(Object target, String method, int value) {
        try {
            Method m = target.getClass().getMethod(method, int.class);
            m.invoke(target, value);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean hasClass(String name) {
        try {
            Class.forName(name);
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
