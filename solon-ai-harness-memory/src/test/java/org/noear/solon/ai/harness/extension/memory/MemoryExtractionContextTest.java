package org.noear.solon.ai.harness.extension.memory;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.snack4.ONode;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.InputOutcome;
import org.noear.solon.ai.mount.source.InMemoryMountSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 后台提取接着主会话上下文问一句（与 ZCode 同）：请求前缀与主会话一致（系统提示词、工具、消息），
 * 末尾多一条提取指令；读写只限记忆目录；不写进主会话；不会自己触发自己
 */
public class MemoryExtractionContextTest {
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

    @Test
    public void extractionContinuesMainContext() throws Throwable {
        ChatConfig model = new ChatConfig();
        model.setName("fake");
        model.setModel("gpt-test");
        model.setApiUrl(apiUrl);
        model.setApiKey("sk-test");

        InMemoryMountSource memorySource = new InMemoryMountSource();
        MemoryExtension memory = MemoryExtension.builder().workspaceSource(memorySource).extractEnabled(true).build();
        Map<String, AgentSession> sessions = new ConcurrentHashMap<>();
        HarnessEngine engine = HarnessEngine.of(workspace.toString(), workspace.resolve("home").toString())
                .sessionProvider((id, parentId, c) -> sessions.computeIfAbsent(id, InMemoryAgentSession::of))
                .toolsAdd(Collections.singletonList("**"))
                .modelAdd(model)
                .defaultModel("fake")
                .extensionAdd(memory)
                .build();
        try {
            AgentSession session = sessions.computeIfAbsent("s1", InMemoryAgentSession::of);

            replies.add(text("好的，记下了。"));                                          // 主会话这一轮
            replies.add(toolCall("c1", "bash", "{\"command\":\"ls\"}"));                // 提取：越界的被拒
            replies.add(toolCall("c2", "write",
                    "{\"file_path\":\"@workspace-memory/jdk8.md\",\"content\":\"---\\nname: jdk8\\n---\\n只能用 Java 8\\n\"}"));
            replies.add(text("done"));

            // 本轮按请求指定英文（与引擎缺省语言不同）：提取必须沿用本轮配置，前缀才一致
            InputOutcome outcome = engine.handle(HarnessInput.of(session, "Please remember: this project must stick to Java 8 syntax")
                    .locale(Locale.ENGLISH));
            assertEquals(InputOutcome.Kind.TASK, outcome.getKind(), String.valueOf(outcome));
            outcome.getRequest().call();

            long deadline = System.currentTimeMillis() + 10_000;
            while (memory.isExtracting("s1") && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertFalse(memory.isExtracting("s1"));
            assertEquals(4, requests.size(), "主会话 1 次 + 提取 3 次；提取结束后不会再调度自己");

            ONode main = requests.get(0);
            ONode first = requests.get(1);
            // 前缀一致：系统提示词、工具清单、主会话发出的消息
            assertEquals(main.get("tools").toJson(), first.get("tools").toJson(), "工具清单与主会话相同");
            List<ONode> mainMsgs = main.get("messages").getArray();
            List<ONode> extractMsgs = first.get("messages").getArray();
            for (int i = 0; i < mainMsgs.size(); i++) {
                assertEquals(mainMsgs.get(i).toJson(), extractMsgs.get(i).toJson(), "第 " + i + " 条与主会话相同");
            }
            // 接着：主会话的答复 + 提取指令
            assertEquals("好的，记下了。", extractMsgs.get(mainMsgs.size()).get("content").getString());
            String instruction = extractMsgs.get(extractMsgs.size() - 1).get("content").getString();
            assertTrue(instruction.contains("memory extraction subagent"), instruction);
            assertEquals(mainMsgs.size() + 2, extractMsgs.size());

            // 越界工具被拒（拒绝原因作为工具结果），记忆目录内的写入生效
            String denied = requests.get(2).get("messages").getArray().stream()
                    .filter(m -> "tool".equals(m.get("role").getString()))
                    .map(m -> m.get("content").getString()).findFirst().orElse("");
            assertTrue(denied.contains("memory extraction may only use"), denied);
            assertTrue(memorySource.readStringOrNull("jdk8.md").contains("Java 8"));

            // 主会话不受影响
            assertTrue(session.getMessages().stream().noneMatch(m -> m.getContent() != null && m.getContent().contains("memory extraction")),
                    "提取在临时会话里跑，不写进主会话");

            // 提取运行结束时不会给临时会话再调度一次
            Thread.sleep(200);
            assertFalse(memory.isExtracting(MemoryExtension.EXTRACT_AGENT + ":s1"));
            assertEquals(4, requests.size());
        } finally {
            engine.shutdown();
        }
    }
}
