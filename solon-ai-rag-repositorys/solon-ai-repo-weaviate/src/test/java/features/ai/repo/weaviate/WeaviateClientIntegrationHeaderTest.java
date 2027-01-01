package features.ai.repo.weaviate;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.rag.repository.weaviate.GraphQLResponse;
import org.noear.solon.ai.rag.repository.weaviate.WeaviateClient;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * WeaviateClient 集成标识请求头测试（使用本地 HttpServer，不依赖外部 Weaviate 服务）
 */
public class WeaviateClientIntegrationHeaderTest {

    private static final String HEADER_NAME = "X-Weaviate-Client-Integration";

    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> capturedIntegrationHeader = new AtomicReference<>();
    private final AtomicReference<String> capturedAuthHeader = new AtomicReference<>();

    @BeforeEach
    public void setUp() throws IOException {
        capturedIntegrationHeader.set(null);
        capturedAuthHeader.set(null);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            capturedIntegrationHeader.set(exchange.getRequestHeaders().getFirst(HEADER_NAME));
            capturedAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));

            byte[] response = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(response);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    public void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    public void getSchemaSendsIntegrationHeader() throws IOException {
        WeaviateClient client = new WeaviateClient(baseUrl);
        client.getSchema();

        String header = capturedIntegrationHeader.get();
        assertNotNull(header, "Expected X-Weaviate-Client-Integration header to be sent");
        assertTrue(header.startsWith("solon-ai/"), "Unexpected header value: " + header);
        assertTrue(header.length() > "solon-ai/".length(), "Expected version segment in header: " + header);
    }

    @Test
    public void executeGraphQLSendsIntegrationHeaderWithAuth() throws IOException {
        WeaviateClient client = new WeaviateClient(baseUrl, "secret-token");
        client.executeGraphQL("{ Get { Test { content } } }", GraphQLResponse.class);

        String header = capturedIntegrationHeader.get();
        assertNotNull(header, "Expected X-Weaviate-Client-Integration header to be sent");
        assertTrue(header.startsWith("solon-ai/"), "Unexpected header value: " + header);
        assertEquals("Bearer secret-token", capturedAuthHeader.get());
    }

    @Test
    public void objectExistsSendsIntegrationHeader() throws IOException {
        WeaviateClient client = new WeaviateClient(baseUrl);
        assertTrue(client.objectExists("TestClass", "id-1"));

        String header = capturedIntegrationHeader.get();
        assertNotNull(header, "Expected X-Weaviate-Client-Integration header to be sent");
        assertEquals(WeaviateClient.getClientIntegration(), header);
        assertTrue(header.startsWith("solon-ai/"), "Unexpected header value: " + header);
    }

    @Test
    public void resolveClientIntegrationReadsVersionFromPomProperties() {
        String pomProps = "groupId=org.noear\nartifactId=solon-ai-repo-weaviate\nversion=4.3.0-SNAPSHOT\n";
        ByteArrayInputStream in = new ByteArrayInputStream(pomProps.getBytes(StandardCharsets.UTF_8));
        assertEquals("solon-ai/4.3.0-SNAPSHOT", WeaviateClient.resolveClientIntegration(in));
    }

    @Test
    public void resolveClientIntegrationTrimsWhitespace() {
        String pomProps = "version=  3.9.1  \n";
        ByteArrayInputStream in = new ByteArrayInputStream(pomProps.getBytes(StandardCharsets.UTF_8));
        assertEquals("solon-ai/3.9.1", WeaviateClient.resolveClientIntegration(in));
    }

    @Test
    public void resolveClientIntegrationFallsBackSafelyWhenMissingOrBlank() {
        String fromNull = WeaviateClient.resolveClientIntegration(null);
        assertTrue(fromNull.startsWith("solon-ai/"), "Unexpected fallback value: " + fromNull);
        assertTrue(fromNull.length() > "solon-ai/".length());

        ByteArrayInputStream blank = new ByteArrayInputStream("version=   \n".getBytes(StandardCharsets.UTF_8));
        String fromBlank = WeaviateClient.resolveClientIntegration(blank);
        assertTrue(fromBlank.startsWith("solon-ai/"), "Unexpected fallback value: " + fromBlank);
        assertTrue(fromBlank.length() > "solon-ai/".length());
    }
}
