package features.ai.mcp.modern;

import demo.ai.mcp.modern.ModernServerApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.annotation.PromptMapping;
import org.noear.solon.ai.annotation.ResourceMapping;
import org.noear.solon.ai.annotation.ToolMapping;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.MethodPromptProvider;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.resource.MethodResourceProvider;
import org.noear.solon.ai.chat.tool.MethodToolProvider;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.mcp.McpChannel;
import org.noear.solon.ai.mcp.McpProtocol;
import org.noear.solon.ai.mcp.client.McpClientProvider;
import org.noear.solon.ai.mcp.client.McpClientProviders;
import org.noear.solon.ai.mcp.client.McpServerParameters;
import org.noear.solon.ai.mcp.client.McpClientTestAccess;
import org.noear.solon.ai.mcp.server.McpServerEndpointProvider;
import org.noear.solon.annotation.Param;
import org.noear.solon.test.SolonTest;
import reactor.core.publisher.Mono;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 新协议：异步返回值、执行线程（blocking 开关）、以及只支持旧协议的入口对 protocol=modern 的处理
 *
 * @author noear
 * @since 4.3
 */
@SolonTest(ModernServerApp.class)
public class ModernAsyncAndThreadingTest {
    static final String ASYNC_URL = "http://localhost:8083/modern-async/mcp";
    static final String BLOCKING_URL = "http://localhost:8083/modern-async-blocking/mcp";

    static McpServerEndpointProvider asyncEndpoint;
    static McpServerEndpointProvider blockingEndpoint;
    static McpClientProvider asyncClient;
    static McpClientProvider blockingClient;

    /**
     * 返回异步结果（Mono 在 Reactor 的 parallel 线程上完成；CompletableFuture 在普通线程池上完成）
     */
    public static class AsyncTools {
        @ToolMapping(description = "延迟返回（Mono）")
        public Mono<String> monoTool(@Param(description = "名字") String name) {
            return Mono.delay(Duration.ofMillis(20)).map(x -> "mono:" + name);
        }

        @ToolMapping(description = "延迟返回（CompletableFuture）")
        public CompletableFuture<String> futureTool() {
            return CompletableFuture.supplyAsync(() -> "future");
        }

        @ToolMapping(description = "延迟失败（Mono）")
        public Mono<String> monoFailTool() {
            return Mono.delay(Duration.ofMillis(20)).flatMap(x -> Mono.error(new IllegalStateException("mono-failed")));
        }

        @ToolMapping(description = "返回执行线程名")
        public String threadName() {
            return Thread.currentThread().getName();
        }

        @ResourceMapping(uri = "async://value", description = "延迟读取（Mono）", mimeType = "text/plain")
        public Mono<String> monoResource() {
            return Mono.delay(Duration.ofMillis(20)).map(x -> "async-value");
        }

        @PromptMapping(description = "延迟生成提示词（Mono）")
        public Mono<ChatMessage> monoPrompt(@Param(description = "主题") String topic) {
            return Mono.delay(Duration.ofMillis(20)).map(x -> ChatMessage.ofUser("about " + topic));
        }
    }

    @BeforeAll
    public static void bef() {
        asyncEndpoint = buildEndpoint("modern-async", "/modern-async/mcp", false);
        blockingEndpoint = buildEndpoint("modern-async-blocking", "/modern-async-blocking/mcp", true);

        asyncClient = McpClientProvider.builder().url(ASYNC_URL).protocol(McpProtocol.MODERN).build();
        blockingClient = McpClientProvider.builder().url(BLOCKING_URL).protocol(McpProtocol.MODERN).build();
    }

    @AfterAll
    public static void aft() {
        asyncClient.close();
        blockingClient.close();
        asyncEndpoint.stop();
        blockingEndpoint.stop();
    }

    private static McpServerEndpointProvider buildEndpoint(String name, String path, boolean blocking) {
        McpServerEndpointProvider endpoint = McpServerEndpointProvider.builder()
                .name(name)
                .channel(McpChannel.STREAMABLE)
                .protocol(McpProtocol.MODERN)
                .mcpEndpoint(path)
                .modern(m -> m.setBlocking(blocking))
                .build();

        AsyncTools tools = new AsyncTools();
        endpoint.addTool(new MethodToolProvider(tools));
        endpoint.addResource(new MethodResourceProvider(tools));
        endpoint.addPrompt(new MethodPromptProvider(tools));
        endpoint.postStart();

        return endpoint;
    }

    /// ///////////// 问题 1：异步返回值不能在非阻塞线程上 block()

    @Test
    public void mono_tool() {
        for (McpClientProvider client : new McpClientProvider[]{asyncClient, blockingClient}) {
            ToolResult result = client.callTool("monoTool", Collections.singletonMap("name", "solon"));
            assertFalse(result.isError(), result.getContent());
            assertEquals("mono:solon", result.getContent());
        }
    }

    @Test
    public void future_tool() {
        for (McpClientProvider client : new McpClientProvider[]{asyncClient, blockingClient}) {
            ToolResult result = client.callTool("futureTool", Collections.emptyMap());
            assertFalse(result.isError(), result.getContent());
            assertEquals("future", result.getContent());
        }
    }

    @Test
    public void mono_tool_error_is_tool_error() {
        //工具出错仍以 isError 结果返回（而不是协议错误 Internal error）
        ToolResult result = asyncClient.callTool("monoFailTool", Collections.emptyMap());
        assertTrue(result.isError());
        assertTrue(result.getContent().contains("mono-failed"), result.getContent());
    }

    @Test
    public void mono_resource() {
        assertEquals("async-value", asyncClient.readResource("async://value").getContent());
        assertEquals("async-value", blockingClient.readResource("async://value").getContent());
    }

    @Test
    public void mono_prompt() {
        Prompt prompt = asyncClient.getPrompt("monoPrompt", Collections.singletonMap("topic", "mcp"));
        assertEquals(1, prompt.getMessages().size());
        assertEquals("about mcp", prompt.getMessages().get(0).getContent());
    }

    /// ///////////// 问题 2：blocking 开关决定执行线程

    @Test
    public void blocking_switch_decides_thread() {
        String nonBlocking = asyncClient.callTool("threadName", Collections.emptyMap()).getContent();
        String blocking = blockingClient.callTool("threadName", Collections.emptyMap()).getContent();

        //非阻塞（默认）：切到 boundedElastic，不占用请求线程
        assertTrue(nonBlocking.contains("boundedElastic"), nonBlocking);
        //阻塞：在请求线程上执行
        assertFalse(blocking.contains("boundedElastic"), blocking);
    }

    /// ///////////// 问题 3：配置入口按 protocol 创建（4.3 起 McpClientProvider 为协商门面，modern 也可用）

    @Test
    public void from_mcp_server_accepts_modern() throws Exception {
        McpServerParameters params = new McpServerParameters();
        params.setType(McpChannel.STREAMABLE);
        params.setProtocol(McpProtocol.MODERN);
        params.setUrl(ASYNC_URL);

        McpClientProvider provider = McpClientProviders.fromMcpServer(params);
        try {
            assertEquals(McpProtocol.MODERN, provider.getProtocol());
            assertEquals(McpClientTestAccess.MODERN, McpClientTestAccess.delegateKind(provider));
            assertEquals("future", provider.callTool("futureTool", Collections.emptyMap()).getContent());

            //旧协议专属能力：说新协议时明确拒绝
            UnsupportedOperationException err = assertThrows(UnsupportedOperationException.class, provider::getClient);
            assertTrue(err.getMessage().contains("legacy"), err.getMessage());
        } finally {
            provider.close();
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    public void deprecated_from_mcp_servers_accepts_modern() throws Exception {
        String json = "{\"mcpServers\": {" +
                "\"a-modern\": {\"type\": \"streamable\", \"protocol\": \"modern\", \"url\": \"" + ASYNC_URL + "\"}" +
                "}}";

        File file = File.createTempFile("mcpServers", ".json");
        file.deleteOnExit();
        Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));

        Map<String, McpClientProvider> providers = McpClientProvider.fromMcpServers(file.toURI().toString());
        try {
            assertEquals(McpProtocol.MODERN, providers.get("a-modern").getProtocol());
        } finally {
            providers.values().forEach(McpClientProvider::close);
        }
    }
}
