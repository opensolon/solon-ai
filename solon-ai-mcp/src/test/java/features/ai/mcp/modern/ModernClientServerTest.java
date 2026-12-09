package features.ai.mcp.modern;

import demo.ai.mcp.modern.ModernServerApp;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.SubscriptionEvent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.noear.solon.Solon;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.FunctionToolDesc;
import org.noear.solon.ai.mcp.client.McpClientProvider;
import org.noear.solon.ai.mcp.client.McpClientTestAccess;
import org.noear.solon.ai.mcp.McpChannel;
import org.noear.solon.ai.mcp.McpProtocol;
import org.noear.solon.ai.mcp.server.McpServerEndpointProvider;
import org.noear.solon.test.SolonTest;

import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 新协议客户端与服务端的端到端测试（含新旧协议并存）
 *
 * @author noear
 * @since 4.3
 */
@SolonTest(ModernServerApp.class)
public class ModernClientServerTest {
    static final String MODERN_URL = "http://localhost:8083/modern/mcp";
    static final String LEGACY_URL = "http://localhost:8083/legacy/mcp";

    static McpClientProvider modernClient = McpClientProvider.builder()
            .url(MODERN_URL)
            .protocol(McpProtocol.MODERN)
            .header("user", "noear")
            .cacheSeconds(0)
            //服务端请求用户确认时（MRTR），由该处理器回答
            .formElicitation(request -> McpSchema.ElicitResult.accept(Collections.singletonMap("ok", true)))
            .build();

    static McpClientProvider legacyClient = McpClientProvider.builder()
            .channel(McpChannel.STREAMABLE)
            .url(LEGACY_URL)
            .header("user", "noear")
            .build();

    @AfterAll
    public static void aft() {
        modernClient.close();
        legacyClient.close();
    }

    @Test
    public void discover() {
        McpSchema.DiscoverResult result = modernClient.discover();
        assertTrue(result.supportedVersions().contains(McpSchema.LATEST_PROTOCOL_VERSION));
        assertNotNull(result.capabilities());
    }

    @Test
    public void tools_list_and_call() {
        Collection<FunctionTool> tools = modernClient.getTools();
        List<String> names = tools.stream().map(FunctionTool::name).collect(Collectors.toList());

        assertTrue(names.contains("getWeather"), names.toString());
        assertTrue(names.contains("bookTable"), names.toString());

        String text = modernClient.callTool("getWeather", Collections.singletonMap("location", "杭州")).getContent();
        assertTrue(text.contains("杭州：晴"), text);
    }

    @Test
    public void function_tool_handle() throws Throwable {
        FunctionTool tool = modernClient.getTools().stream()
                .filter(t -> "getWeather".equals(t.name()))
                .findFirst().get();

        Object rst = tool.handle(Collections.singletonMap("location", "北京"));
        assertTrue(String.valueOf(rst).contains("北京"), String.valueOf(rst));
    }

    @Test
    public void header_is_visible() {
        String text = modernClient.callTool("getHeader", Collections.emptyMap()).getContent();
        assertEquals("noear", text);
    }

    @Test
    public void request_context_is_visible() {
        String text = modernClient.callTool("protocolInfo", Collections.emptyMap()).getContent();
        assertEquals(McpSchema.LATEST_PROTOCOL_VERSION, text);
    }

    @Test
    public void mrtr_elicitation() {
        String text = modernClient.callTool("bookTable", Collections.singletonMap("guests", 4)).getContent();
        assertTrue(text.contains("已预订 4 人"), text);
        assertTrue(text.contains("guests=4"), text);
    }

    @Test
    public void mrtr_without_handler_fails() {
        McpClientProvider noHandler = McpClientProvider.builder()
                .url(MODERN_URL)
                .protocol(McpProtocol.MODERN)
                .build();

        try {
            Throwable err = assertThrows(Throwable.class,
                    () -> noHandler.callTool("bookTable", Collections.singletonMap("guests", 2)));

            //服务端要求的 elicitation 能力客户端未声明：服务端报内部错误或客户端缺少处理器
            assertNotNull(err);
        } finally {
            noHandler.close();
        }
    }

    @Test
    public void resource_read() {
        String text = modernClient.readResource("config://app-version").getContent();
        assertEquals("v4.3.0", text);
    }

    @Test
    public void resource_template_read() {
        assertTrue(modernClient.getResourceTemplates().stream().anyMatch(r -> r.uri().contains("{city}")));

        String text = modernClient.readResource("weather://cities/杭州").getContent();
        assertTrue(text.contains("杭州"), text);
    }

    @Test
    public void prompt_get() {
        Prompt prompt = modernClient.getPrompt("askQuestion", Collections.singletonMap("topic", "MCP"));
        assertEquals(1, prompt.getMessages().size());
        assertTrue(prompt.getMessages().get(0).getContent().contains("MCP"));
    }

    @Test
    public void unknown_tool_fails() {
        assertThrows(Throwable.class, () -> modernClient.callTool("noSuchTool", Collections.emptyMap()));
    }

    @Test
    public void legacy_endpoint_still_works() {
        String text = legacyClient.callTool("getWeather", Collections.singletonMap("location", "杭州")).getContent();
        assertTrue(text.contains("杭州：晴"), text);
    }

    @Test
    public void runtime_add_tool_with_listen() throws Exception {
        List<SubscriptionEvent> events = new CopyOnWriteArrayList<>();

        McpClientProvider listener = McpClientProvider.builder()
                .url(MODERN_URL)
                .protocol(McpProtocol.MODERN)
                .listen(true)
                .changeListener(events::add)
                .build();

        try {
            //等待 Subscribed
            waitFor(() -> events.stream().anyMatch(e -> e instanceof SubscriptionEvent.Subscribed));

            McpServerEndpointProvider endpoint = Solon.context().getBean("modern-weather");

            FunctionToolDesc tool = new FunctionToolDesc("lateTool")
                    .description("运行时添加的工具")
                    .doHandle(args -> "late");

            endpoint.addTool(tool);

            try {
                waitFor(() -> events.stream().anyMatch(e -> e instanceof SubscriptionEvent.ToolsListChanged));

                assertTrue(listener.getTools().stream().anyMatch(t -> "lateTool".equals(t.name())));
                assertEquals("late", listener.callTool("lateTool", Collections.emptyMap()).getContent());
            } finally {
                endpoint.removeTool("lateTool");
            }
        } finally {
            listener.close();
        }
    }

    @Test
    public void programmatic_blocking_endpoint() {
        //编程方式构建新协议端点（阻塞模式：同步处理器在请求线程上执行）
        McpServerEndpointProvider endpoint = McpServerEndpointProvider.builder()
                .name("modern-blocking")
                .channel(McpChannel.STREAMABLE)
                .protocol(McpProtocol.MODERN)
                .mcpEndpoint("/modern-blocking/mcp")
                .modern(m -> {
                    m.setBlocking(true);
                    m.setListTtl(Duration.ofSeconds(60));
                    m.setListCacheScope(McpSchema.CacheScope.PUBLIC);
                })
                .build();

        endpoint.addTool(new FunctionToolDesc("threadName")
                .description("返回执行线程名")
                .doHandle(args -> Thread.currentThread().getName()));

        endpoint.postStart();

        McpClientProvider client = McpClientProvider.builder()
                .url("http://localhost:8083/modern-blocking/mcp")
                .protocol(McpProtocol.MODERN)
                .build();

        try {
            McpSchema.ListToolsResult listed = McpClientTestAccess.modernClient(client).tools().list();
            assertEquals(60_000L, listed.ttlMs());
            assertEquals(McpSchema.CacheScope.PUBLIC, listed.cacheScope());

            String threadName = client.callTool("threadName", Collections.emptyMap()).getContent();
            //阻塞模式不会切到 boundedElastic
            assertFalse(threadName.contains("boundedElastic"), threadName);
        } finally {
            client.close();
            endpoint.stop();
        }
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10);
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        fail("condition not met in time");
    }
}
