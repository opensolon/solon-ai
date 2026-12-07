package org.noear.solon.ai.harness.extension.loop;

import com.sun.net.httpserver.HttpServer;
import org.noear.solon.ai.chat.ChatConfig;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/** 本机模型桩：程序轮仍经过真正的受理、推理和终态结算。 */
final class LoopTestModel implements AutoCloseable {
    private final HttpServer server;
    final AtomicInteger calls = new AtomicInteger();
    volatile boolean fail;

    LoopTestModel(String answer) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                calls.incrementAndGet();
                boolean failed = fail;
                String json = failed ? "{\"error\":{\"message\":\"model down\"}}"
                        : "{\"id\":\"one\",\"object\":\"chat.completion\",\"model\":\"test\",\"choices\":["
                        + "{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"" + answer
                        + "\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}";
                byte[] response = json.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(failed ? 400 : 200, response.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(response);
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    ChatConfig config() {
        ChatConfig model = new ChatConfig();
        model.setName("loop-test");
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
