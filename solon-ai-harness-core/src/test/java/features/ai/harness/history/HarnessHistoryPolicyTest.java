package features.ai.harness.history;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.snack4.ONode;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.history.HistoryMode;
import org.noear.solon.ai.agent.history.HistoryPolicies;
import org.noear.solon.ai.agent.react.ReActInterceptor;
import org.noear.solon.ai.agent.react.ReActOptionsAmend;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.HarnessExtension;
import org.noear.solon.ai.harness.InterruptMode;
import org.noear.solon.ai.harness.agent.ToolName;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.InputOutcome;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 引擎层历史策略：缺省 simple、引擎配置与热更新、扩展按轮次覆盖
 */
public class HarnessHistoryPolicyTest {
    @TempDir
    Path workspace;

    private HttpServer server;
    private String apiUrl;
    private final Deque<String> replies = new ArrayDeque<>();
    private final List<ONode> requests = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handle);
        server.start();
        apiUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
    }

    @AfterEach
    public void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private synchronized void handle(HttpExchange exchange) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (InputStream in = exchange.getRequestBody()) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) {
                buf.write(b, 0, n);
            }
        }
        requests.add(ONode.ofJson(new String(buf.toByteArray(), StandardCharsets.UTF_8)));

        String reply = replies.isEmpty() ? text("done") : replies.poll();
        byte[] body = reply.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static String text(String content) {
        return "{\"id\":\"x\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":"
                + ONode.ofBean(content).toJson() + "},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";
    }

    private static String toolCall(String id, String name, String argsJson) {
        return "{\"id\":\"x\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,"
                + "\"tool_calls\":[{\"id\":\"" + id + "\",\"type\":\"function\",\"function\":{\"name\":\"" + name + "\",\"arguments\":"
                + ONode.ofBean(argsJson).toJson() + "}}]},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";
    }

    private HarnessEngine engine(HarnessEngine.Builder builder) {
        return builder.build();
    }

    private HarnessEngine.Builder builder() {
        ChatConfig model = new ChatConfig();
        model.setName("fake");
        model.setModel("gpt-test");
        model.setApiUrl(apiUrl);
        model.setApiKey("sk-test");

        return HarnessEngine.of(workspace.toString(), workspace.resolve("home").toString())
                .sessionProvider((id, parentId, c) -> InMemoryAgentSession.of(id))
                .memoryEnabled(false)
                .toolsAdd(ToolName.TOOL_LS)
                .modelAdd(model)
                .defaultModel("fake");
    }

    private void run(HarnessEngine engine, HarnessInput input) throws Throwable {
        InputOutcome outcome = engine.handle(input);
        assertEquals(InputOutcome.Kind.TASK, outcome.getKind(), String.valueOf(outcome));
        outcome.getRequest().call();
    }

    /** 第一轮：一次 ls 工具调用 + 最终答复 */
    private void firstRound(HarnessEngine engine, AgentSession session, HarnessInput input) throws Throwable {
        Files.write(workspace.resolve("a.txt"), "hello".getBytes(StandardCharsets.UTF_8));
        replies.add(toolCall("call_1", "ls", "{\"path\":\".\"}"));
        replies.add(text("目录里有 a.txt"));
        run(engine, input);
    }

    private List<String> lastRoles() {
        List<String> list = new ArrayList<>();
        for (ONode m : requests.get(requests.size() - 1).get("messages").getArray()) {
            list.add(m.get("role").getString());
        }
        return list;
    }

    @Test
    public void defaultsToSimple() throws Throwable {
        HarnessEngine engine = engine(builder());
        AgentSession session = engine.getSession("s1");
        assertEquals(HistoryMode.SIMPLE, HistoryPolicies.modeOf(engine.getHistoryPolicy()));

        firstRound(engine, session, HarnessInput.of(session, "看看目录"));
        replies.add(text("好的"));
        run(engine, HarnessInput.of(session, "继续"));

        assertFalse(lastRoles().contains("tool"), "缺省不回放工具过程: " + lastRoles());
    }

    @Test
    public void engineDefaultFullReplaysProcess() throws Throwable {
        HarnessEngine engine = engine(builder().historyPolicy(HistoryPolicies.full()));
        AgentSession session = engine.getSession("s2");

        firstRound(engine, session, HarnessInput.of(session, "看看目录"));
        replies.add(text("好的"));
        run(engine, HarnessInput.of(session, "继续"));

        assertTrue(lastRoles().contains("tool"), "引擎缺省 full 应回放工具过程: " + lastRoles());
    }

    @Test
    public void engineDefaultHotSwapsWithoutRebuild() throws Throwable {
        HarnessEngine engine = engine(builder());
        AgentSession session = engine.getSession("s3");

        //运行中改引擎缺省（宿主设置页保存）：下一轮新消息即生效，不重建代理
        engine.setHistoryPolicy(HistoryPolicies.full());
        firstRound(engine, session, HarnessInput.of(session, "看看目录"));
        replies.add(text("好的"));
        run(engine, HarnessInput.of(session, "继续"));
        assertTrue(lastRoles().contains("tool"), "切到 full 后应回放: " + lastRoles());

        //切回缺省：只带结论
        engine.setHistoryPolicy(null);
        assertEquals(HistoryMode.SIMPLE, HistoryPolicies.modeOf(engine.getHistoryPolicy()));
        replies.add(text("好的"));
        run(engine, HarnessInput.of(session, "再继续"));
        assertFalse(lastRoles().contains("tool"), "切回 final 后不回放: " + lastRoles());
    }

    @Test
    public void interruptedRunStillReplaysCompletedTools() throws Throwable {
        //第一轮：ls 做完后，第二次推理卡住，用户中断；最终答复是引擎补写的取消消息
        CountDownLatch blocked = new CountDownLatch(1);
        AtomicInteger reasons = new AtomicInteger();
        ReActInterceptor blocker = new ReActInterceptor() {
            @Override
            public void onReasonStart(ReActTrace trace, StringBuilder systemPromptBuf) {
                if (reasons.incrementAndGet() == 2) {
                    blocked.countDown();
                    try {
                        new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        throw new IllegalStateException("interrupted", e);
                    }
                }
            }
        };

        HarnessEngine engine = engine(builder().historyPolicy(HistoryPolicies.tiered()).extensionAdd(new HarnessExtension() {
            @Override
            public void onRequestAssemble(HarnessEngine e, String agentName, boolean isDelegated, ReActOptionsAmend o) {
                o.interceptorAdd(blocker);
            }
        }));
        AgentSession session = engine.getSession("s5");

        Files.write(workspace.resolve("a.txt"), "hello".getBytes(StandardCharsets.UTF_8));
        replies.add(toolCall("call_1", "ls", "{\"path\":\".\"}"));
        InputOutcome outcome = engine.handle(HarnessInput.of(session, "看看目录"));
        assertEquals(InputOutcome.Kind.TASK, outcome.getKind(), String.valueOf(outcome));

        //同步调用同样登记运行句柄（中断即打断执行线程）；假模型只回非流式应答
        CountDownLatch ended = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            try {
                outcome.getRequest().call();
            } catch (Throwable ignored) {
                //被中断：拦截器抛出
            } finally {
                ended.countDown();
            }
        });
        worker.start();

        assertTrue(blocked.await(10, TimeUnit.SECONDS), "第二次推理未到达: " + session.getMessages());
        assertTrue(engine.interrupt(session, InterruptMode.INTERRUPT_ALL).getValue());
        assertTrue(ended.await(10, TimeUnit.SECONDS), "中断后未结束");

        //被中断的一轮只有提问与取消消息，取消消息带着该轮的历史标记
        List<ChatMessage> messages = session.getMessages();
        assertEquals(2, messages.size(), String.valueOf(messages));
        ChatMessage cancel = messages.get(1);
        assertEquals("用户已取消任务.", cancel.getContent());
        assertEquals(messages.get(0).getMetadata().get(AgentTrace.META_RUN_ID), cancel.getMetadata().get(AgentTrace.META_RUN_ID));

        //下一轮（如「继续」）能看到上一轮已完成的工具调用与结果
        replies.add(text("好的"));
        run(engine, HarnessInput.of(session, "继续"));
        assertEquals(Arrays.asList("system", "user", "assistant", "tool", "assistant", "user"), lastRoles());
        ONode replay = requests.get(requests.size() - 1).get("messages");
        assertEquals("call_1", replay.get(2).get("tool_calls").get(0).get("id").getString());
        assertEquals("call_1", replay.get(3).get("tool_call_id").getString());
        assertTrue(replay.get(3).get("content").getString().contains("a.txt"), replay.toJson());
    }

    @Test
    public void extensionOverridesEngineDefault() throws Throwable {
        //按轮次覆盖走通用入口：扩展在 onRequestAssemble 里写（框架不提供会话级选择）
        HarnessEngine engine = engine(builder().extensionAdd(new HarnessExtension() {
            @Override
            public void onRequestAssemble(HarnessEngine e, String agentName, boolean isDelegated, ReActOptionsAmend o) {
                o.historyPolicy(HistoryPolicies.full());
            }
        }));
        AgentSession session = engine.getSession("s4");
        assertEquals(HistoryMode.SIMPLE, HistoryPolicies.modeOf(engine.getHistoryPolicy()));

        firstRound(engine, session, HarnessInput.of(session, "看看目录"));
        replies.add(text("好的"));
        run(engine, HarnessInput.of(session, "继续"));
        assertTrue(lastRoles().contains("tool"), "扩展覆盖为 full 应回放: " + lastRoles());
    }
}
