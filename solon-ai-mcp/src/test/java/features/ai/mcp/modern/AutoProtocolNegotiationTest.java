package features.ai.mcp.modern;

import demo.ai.mcp.modern.ModernServerApp;
import demo.ai.mcp.modern.server.McpMethodCounter;
import org.junit.jupiter.api.Test;
import org.noear.snack4.ONode;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.mcp.McpChannel;
import org.noear.solon.ai.mcp.McpProtocol;
import org.noear.solon.ai.mcp.client.McpClientProperties;
import org.noear.solon.ai.mcp.client.McpClientProvider;
import org.noear.solon.ai.mcp.client.McpClientProviders;
import org.noear.solon.ai.mcp.client.McpClientTestAccess;
import org.noear.solon.ai.mcp.client.McpProtocolProbeException;
import org.noear.solon.ai.mcp.client.McpServerParameters;
import org.noear.solon.core.Props;
import org.noear.solon.test.SolonTest;

import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * McpClientProvider（协议协商门面）：缺省自动协商，先探测新协议，不支持时回退旧协议
 *
 * @author noear
 * @since 4.3
 */
@SolonTest(ModernServerApp.class)
public class AutoProtocolNegotiationTest {
    static final String MODERN_URL = "http://localhost:8083/modern/mcp";
    static final String LEGACY_URL = "http://localhost:8083/legacy/mcp";

    private static McpClientProvider client(String url, String protocol) {
        return McpClientProvider.builder()
                .url(url)
                .protocol(protocol)
                .header("user", "noear")
                .build();
    }

    private static List<String> names(McpClientProvider provider) {
        return provider.getTools().stream().map(FunctionTool::name).collect(Collectors.toList());
    }

    /**
     * 只接受连接、从不答复的服务（模拟卡住的服务端）
     */
    private static ServerSocket silentServer(AtomicInteger accepted) throws Exception {
        ServerSocket silent = new ServerSocket(0);
        Thread acceptor = new Thread(() -> {
            try {
                while (true) {
                    Socket socket = silent.accept();
                    accepted.incrementAndGet();
                    InputStream in = socket.getInputStream();
                    Thread reader = new Thread(() -> {
                        try {
                            while (in.read() >= 0) {
                                //吞掉请求，不答复
                            }
                        } catch (Exception ignored) {
                        }
                    });
                    reader.setDaemon(true);
                    reader.start();
                }
            } catch (Exception ignored) {
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
        return silent;
    }

    @Test
    public void builder_defaults_to_auto_and_negotiates_modern() {
        McpClientProvider provider = client(MODERN_URL, null);
        try {
            assertEquals(McpProtocol.AUTO, provider.getProtocolMode());
            assertNull(provider.getProtocol(), "构建不发生网络请求，协商在第一次使用时进行");

            assertTrue(names(provider).contains("getWeather"));
            assertEquals(McpProtocol.MODERN, provider.getProtocol());
            assertEquals(McpClientTestAccess.MODERN, McpClientTestAccess.delegateKind(provider));

            assertEquals("2026-07-28", provider.callTool("protocolInfo", Collections.emptyMap()).getContent());
            assertEquals("noear", provider.callTool("getHeader", Collections.emptyMap()).getContent());
            assertNull(provider.getServerInfo(), "新协议没有 serverInfo");
        } finally {
            provider.close();
        }
    }

    @Test
    public void auto_falls_back_to_legacy() {
        McpClientProvider provider = client(LEGACY_URL, McpProtocol.AUTO);
        try {
            assertTrue(names(provider).contains("getWeather"));
            assertEquals(McpProtocol.LEGACY, provider.getProtocol());
            assertEquals(McpClientTestAccess.LEGACY, McpClientTestAccess.delegateKind(provider));

            String text = provider.callTool("getWeather", Collections.singletonMap("location", "杭州")).getContent();
            assertTrue(text.contains("杭州"), text);

            //旧协议专属能力在实际说旧协议时转发
            assertNotNull(provider.getClient());
            assertNotNull(provider.getServerInfo());
        } finally {
            provider.close();
        }
    }

    @Test
    public void injection_constructor_reads_protocol() {
        //配置注入（@Inject("${..}") McpClientProvider / toBean）走 Properties 构造：protocol 一并绑定
        Properties props = new Properties();
        props.setProperty("url", MODERN_URL);
        props.setProperty("protocol", "modern");
        McpClientProvider provider = Props.from(props).toBean(McpClientProvider.class);
        try {
            assertEquals(McpProtocol.MODERN, provider.getProtocolMode());
            assertEquals(McpProtocol.MODERN, provider.getProtocol());
            assertTrue(names(provider).contains("getWeather"));
        } finally {
            provider.close();
        }
    }

    @Test
    public void injection_binds_modern_options() {
        //新协议专属选项与其它选项写在一起（处理器类选项只能在代码里设置）
        Properties props = new Properties();
        props.setProperty("url", MODERN_URL);
        props.setProperty("listen", "true");
        props.setProperty("callTimeout", "PT12S");
        McpClientProperties bound = Props.from(props).toBean(McpClientProperties.class);
        assertTrue(bound.isListen());
        assertEquals(Duration.ofSeconds(12), bound.getCallTimeout());
        assertEquals(Duration.ofSeconds(5), bound.getListenRetryInterval(), "未配置的项保留缺省值");
    }

    @Test
    public void discover_only_for_modern() {
        McpClientProvider modern = client(MODERN_URL, null);
        McpClientProvider legacy = client(LEGACY_URL, null);
        try {
            assertNotNull(modern.discover(), "会完成协商；新协议返回服务发现结果");
            assertTrue(modern.discover().supportedVersions().contains("2026-07-28"));
            assertEquals(McpProtocol.MODERN, modern.getProtocol());

            assertNull(legacy.discover(), "实际使用旧协议时返回 null");
            assertEquals(McpProtocol.LEGACY, legacy.getProtocol());
        } finally {
            modern.close();
            legacy.close();
        }
    }

    @Test
    public void allowed_and_disallowed_tools_apply_after_negotiation() {
        McpClientProvider provider = client(MODERN_URL, null);
        provider.setDisallowedTools(Collections.singletonList("bookTable"));
        try {
            List<String> active = provider.getToolsActivated().stream().map(FunctionTool::name).collect(Collectors.toList());
            assertFalse(active.contains("bookTable"), active.toString());
            assertTrue(active.contains("getWeather"), active.toString());

            provider.setDisallowedTools(Collections.singletonList("getWeather"));
            active = provider.getToolsActivated().stream().map(FunctionTool::name).collect(Collectors.toList());
            assertFalse(active.contains("getWeather"), "协商后改黑名单要转给实际客户端");
        } finally {
            provider.close();
        }
    }

    @Test
    public void unreachable_fails_without_caching() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }

        McpClientProvider provider = McpClientProvider.builder()
                .url("http://localhost:" + port + "/mcp")
                .timeout(Duration.ofSeconds(2))
                .build();
        try {
            RuntimeException e = assertThrows(RuntimeException.class, provider::getTools);
            assertNotNull(McpProtocolProbeException.findIn(e), "旧协议的异常原样抛出，探测失败的原因挂在 suppressed 上");
            assertEquals(McpClientTestAccess.NONE, McpClientTestAccess.delegateKind(provider), "协商失败不记住结果，下次使用重新协商");
            assertNull(provider.getProtocol());
        } finally {
            provider.close();
        }
    }

    @Test
    public void unanswered_probe_falls_back_within_probe_timeout() throws Exception {
        //探测按限时放弃，再回退旧协议（同样无答复，按配置超时失败）
        try (ServerSocket silent = silentServer(new AtomicInteger())) {
            McpClientProvider provider = McpClientProvider.builder()
                    .url("http://localhost:" + silent.getLocalPort() + "/mcp")
                    .timeout(Duration.ofSeconds(2))
                    .probeTimeout(Duration.ofMillis(500))
                    .build();
            try {
                long start = System.currentTimeMillis();
                RuntimeException e = assertThrows(RuntimeException.class, provider::getTools);
                long cost = System.currentTimeMillis() - start;

                McpProtocolProbeException probe = McpProtocolProbeException.findIn(e);
                assertNotNull(probe);
                assertTrue(probe.getMessage().contains("server/discover timed out"), probe.getMessage());
                assertTrue(cost < 20_000, "cost: " + cost);
            } finally {
                provider.close();
            }
        }
    }

    @Test
    public void probe_timeout_defaults() {
        //与 ZCode 一致：min(5 秒, timeout / 2)
        assertEquals(Duration.ofSeconds(5), client(MODERN_URL, null).getProbeTimeout());

        McpClientProvider shortTimeout = McpClientProvider.builder().url(MODERN_URL).timeout(Duration.ofSeconds(4)).build();
        assertEquals(Duration.ofSeconds(2), shortTimeout.getProbeTimeout());

        McpClientProvider explicit = McpClientProvider.builder().url(MODERN_URL).probeTimeout(Duration.ofSeconds(9)).build();
        assertEquals(Duration.ofSeconds(9), explicit.getProbeTimeout());
    }

    @Test
    public void close_during_probe_does_not_fall_back() throws Exception {
        AtomicInteger accepted = new AtomicInteger();
        try (ServerSocket silent = silentServer(accepted)) {
            McpClientProvider provider = McpClientProvider.builder()
                    .url("http://localhost:" + silent.getLocalPort() + "/mcp")
                    .timeout(Duration.ofSeconds(5))
                    .probeTimeout(Duration.ofSeconds(1))
                    .build();

            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread user = new Thread(() -> {
                try {
                    provider.getTools();
                } catch (Throwable e) {
                    error.set(e);
                }
            });
            user.start();
            Thread.sleep(300);
            provider.close();
            user.join(15_000);

            assertNotNull(error.get());
            assertTrue(String.valueOf(error.get().getMessage()).contains("closed"), String.valueOf(error.get()));
            assertEquals(1, accepted.get(), "探测期间被关闭：不应再发起旧协议连接");
            assertEquals(McpClientTestAccess.NONE, McpClientTestAccess.delegateKind(provider));
        }
    }

    @Test
    public void explicit_protocol_and_sse() {
        McpClientProvider legacy = McpClientProvider.builder().channel(McpChannel.STREAMABLE).url(LEGACY_URL)
                .protocol(McpProtocol.LEGACY).build();
        McpClientProvider modern = client(MODERN_URL, McpProtocol.MODERN);
        McpClientProvider sse = McpClientProvider.builder().channel(McpChannel.SSE).url(LEGACY_URL).build();
        try {
            assertEquals(McpProtocol.LEGACY, legacy.getProtocol(), "显式协议在构建时确定");
            assertEquals(McpClientTestAccess.LEGACY, McpClientTestAccess.delegateKind(legacy));
            assertEquals(McpProtocol.MODERN, modern.getProtocol());
            assertEquals(McpClientTestAccess.MODERN, McpClientTestAccess.delegateKind(modern));
            assertEquals(McpProtocol.LEGACY, sse.getProtocolMode(), "新协议不支持 sse：直接用旧协议");
        } finally {
            legacy.close();
            modern.close();
            sse.close();
        }

        assertThrows(IllegalArgumentException.class, () -> client(MODERN_URL, "v2"));
        assertThrows(IllegalArgumentException.class, () -> McpClientProvider.builder()
                .channel(McpChannel.SSE).url(LEGACY_URL).protocol(McpProtocol.MODERN).build());
        assertThrows(IllegalArgumentException.class, () -> new McpClientProvider(new McpClientProperties()),
                "stdio（未给 url）缺 command");
    }

    @Test
    public void reopen_after_close_for_each_protocol() {
        //显式旧协议：重新连接；之后 close 要真正关掉实际客户端（不泄漏连接与心跳）
        McpClientProvider legacy = client(LEGACY_URL, McpProtocol.LEGACY);
        //显式新协议：重新创建
        McpClientProvider modern = client(MODERN_URL, McpProtocol.MODERN);
        //自动协商（已协商成旧协议）：重新协商
        McpClientProvider negotiated = client(LEGACY_URL, null);
        //自动协商（尚未协商就关闭）
        McpClientProvider fresh = client(MODERN_URL, null);

        for (McpClientProvider p : new McpClientProvider[]{legacy, modern, negotiated, fresh}) {
            if (p != fresh) {
                assertTrue(names(p).contains("getWeather"));
            }

            p.close();
            p.reopen();
            try {
                assertTrue(names(p).contains("getWeather"), "reopen 后可再用：" + p);
            } finally {
                p.close();
            }
            assertTrue(McpClientTestAccess.delegateClosed(p), "reopen 后再 close 要关掉实际客户端：" + p);
        }

        assertEquals(McpProtocol.LEGACY, negotiated.getProtocol());
        assertEquals(McpProtocol.MODERN, fresh.getProtocol());
    }

    @Test
    public void listen_starts_only_after_negotiating_modern() throws Exception {
        //服务端只说旧协议：探测阶段不开监听（此前会先向旧协议端点发一次 subscriptions/listen）
        int before = McpMethodCounter.count("subscriptions/listen");
        McpClientProvider legacy = McpClientProvider.builder().url(LEGACY_URL).listen(true).build();
        try {
            assertTrue(names(legacy).contains("getWeather"));
            assertEquals(McpProtocol.LEGACY, legacy.getProtocol());
            Thread.sleep(300);
            assertEquals(before, McpMethodCounter.count("subscriptions/listen"), "协商成旧协议：不应发监听请求");
        } finally {
            legacy.close();
        }

        //服务端说新协议：协商完成后开启监听
        McpClientProvider modern = McpClientProvider.builder().url(MODERN_URL).listen(true).build();
        try {
            assertTrue(names(modern).contains("getWeather"));
            long deadline = System.currentTimeMillis() + 5000;
            while (McpMethodCounter.count("subscriptions/listen") == before && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertTrue(McpMethodCounter.count("subscriptions/listen") > before, "协商成新协议：应开启监听");
        } finally {
            modern.close();
        }
    }

    @Test
    public void mcp_servers_config_defaults_to_auto() throws Exception {
        String json = "{\"mcpServers\":{"
                + "\"plain\":{\"url\":\"" + LEGACY_URL + "\"},"
                + "\"pinned\":{\"type\":\"streamable\",\"protocol\":\"legacy\",\"url\":\"" + LEGACY_URL + "\"}"
                + "}}";

        try (McpClientProviders providers = McpClientProviders.fromMcpServers(ONode.ofJson(json))) {
            assertEquals(2, providers.size());
            assertEquals(McpProtocol.AUTO, providers.getProvider("plain").getProtocolMode(), "不填 type 与 protocol 也可用");
            assertEquals(McpProtocol.LEGACY, providers.getProvider("pinned").getProtocol());
        }

        McpServerParameters params = new McpServerParameters();
        params.setUrl(MODERN_URL);
        McpClientProvider provider = McpClientProviders.fromMcpServer(params);
        try {
            assertNull(provider.getProtocol(), "尚未协商");
            provider.getTools();
            assertEquals(McpProtocol.MODERN, provider.getProtocol());
        } finally {
            provider.close();
        }
    }
}
