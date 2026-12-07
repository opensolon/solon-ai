package org.noear.solon.ai.harness.extension.goal;

import com.sun.net.httpserver.HttpServer;
import org.noear.snack4.ONode;
import org.noear.solon.ai.chat.ChatConfig;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 本地模型端点：只替换模型响应，受理、开轮和结果结算均走实际引擎。 */
final class GoalInboxFixture implements AutoCloseable {
    private final HttpServer server;
    volatile String text = "ok";
    volatile long tokens = 15;

    GoalInboxFixture() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("id", "test");
                response.put("object", "chat.completion");
                Map<String, Object> choice = new LinkedHashMap<>();
                choice.put("index", 0);
                choice.put("finish_reason", "stop");
                Map<String, Object> message = new LinkedHashMap<>();
                message.put("role", "assistant");
                message.put("content", text);
                choice.put("message", message);
                response.put("choices", Collections.singletonList(choice));
                Map<String, Long> usage = new LinkedHashMap<>();
                usage.put("prompt_tokens", tokens);
                usage.put("completion_tokens", 0L);
                usage.put("total_tokens", tokens);
                response.put("usage", usage);
                byte[] body = ONode.serialize(response).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    ChatConfig model() {
        ChatConfig model = new ChatConfig();
        model.setName("goal-test");
        model.setModel("test");
        model.setApiKey("test");
        model.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
        return model;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
