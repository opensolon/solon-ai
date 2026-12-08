package features.ai.mcp.modern;

import demo.ai.mcp.modern.ModernServerApp;
import org.junit.jupiter.api.Test;
import org.noear.snack4.ONode;
import org.noear.solon.net.http.HttpResponse;
import org.noear.solon.net.http.HttpUtils;
import org.noear.solon.test.SolonTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 新协议 HTTP 传输（原始请求）测试：校验状态码、错误码与请求头一致性
 *
 * @author noear
 * @since 4.3
 */
@SolonTest(ModernServerApp.class)
public class ModernServerTransportTest {
    static final String URL = "http://localhost:8083/modern/mcp";
    static final String VERSION = "2026-07-28";

    static String body(Object id, String method, String paramsJson) {
        String meta = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"" + VERSION + "\","
                + "\"io.modelcontextprotocol/clientCapabilities\":{}}";

        String params = (paramsJson == null || paramsJson.isEmpty()) ? "{" + meta + "}" : "{" + paramsJson + "," + meta + "}";

        return "{\"jsonrpc\":\"2.0\",\"id\":" + ONode.serialize(id) + ",\"method\":\"" + method + "\",\"params\":" + params + "}";
    }

    static HttpUtils http() {
        return HttpUtils.http(URL)
                .header("Accept", "application/json, text/event-stream");
    }

    @Test
    public void get_is_405() throws Exception {
        try (HttpResponse resp = http().exec("GET")) {
            assertEquals(405, resp.code());
            assertEquals("POST", resp.header("Allow"));
        }
    }

    @Test
    public void delete_is_405() throws Exception {
        try (HttpResponse resp = http().exec("DELETE")) {
            assertEquals(405, resp.code());
        }
    }

    @Test
    public void non_json_is_415() throws Exception {
        try (HttpResponse resp = http().bodyOfTxt("hello").exec("POST")) {
            assertEquals(415, resp.code());
        }
    }

    @Test
    public void parse_error_is_400() throws Exception {
        try (HttpResponse resp = http().bodyOfJson("{not json").exec("POST")) {
            assertEquals(400, resp.code());
            assertEquals(-32700, ONode.ofJson(resp.bodyAsString()).get("error").get("code").getInt());
        }
    }

    @Test
    public void missing_mcp_method_is_header_mismatch() throws Exception {
        try (HttpResponse resp = http().bodyOfJson(body(1, "server/discover", null)).exec("POST")) {
            assertEquals(400, resp.code());
            assertEquals(-32020, ONode.ofJson(resp.bodyAsString()).get("error").get("code").getInt());
        }
    }

    @Test
    public void mismatched_mcp_name_is_header_mismatch() throws Exception {
        String json = body(1, "tools/call", "\"name\":\"getWeather\",\"arguments\":{\"location\":\"杭州\"}");

        try (HttpResponse resp = http()
                .header("Mcp-Method", "tools/call")
                .header("MCP-Protocol-Version", VERSION)
                .header("Mcp-Name", "otherTool")
                .bodyOfJson(json).exec("POST")) {
            assertEquals(400, resp.code());
            assertEquals(-32020, ONode.ofJson(resp.bodyAsString()).get("error").get("code").getInt());
        }
    }

    @Test
    public void notification_is_202() throws Exception {
        String json = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}";

        try (HttpResponse resp = http().bodyOfJson(json).exec("POST")) {
            assertEquals(202, resp.code());
        }
    }

    @Test
    public void unknown_method_is_404() throws Exception {
        try (HttpResponse resp = http()
                .header("Mcp-Method", "foo/bar")
                .header("MCP-Protocol-Version", VERSION)
                .bodyOfJson(body(1, "foo/bar", null)).exec("POST")) {
            assertEquals(404, resp.code());
            assertEquals(-32601, ONode.ofJson(resp.bodyAsString()).get("error").get("code").getInt());
        }
    }

    @Test
    public void legacy_initialize_is_rejected() throws Exception {
        String json = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"x\",\"version\":\"1\"}}}";

        try (HttpResponse resp = http()
                .header("Mcp-Method", "initialize")
                .bodyOfJson(json).exec("POST")) {
            assertEquals(400, resp.code());
            assertEquals(-32022, ONode.ofJson(resp.bodyAsString()).get("error").get("code").getInt());
        }
    }

    @Test
    public void discover_is_json() throws Exception {
        try (HttpResponse resp = http()
                .header("Mcp-Method", "server/discover")
                .header("MCP-Protocol-Version", VERSION)
                .bodyOfJson(body(1, "server/discover", null)).exec("POST")) {
            assertEquals(200, resp.code());
            assertTrue(resp.contentType().startsWith("application/json"));

            ONode result = ONode.ofJson(resp.bodyAsString()).get("result");
            assertTrue(result.get("supportedVersions").toJson().contains(VERSION));
            assertTrue(result.get("capabilities").hasKey("tools"));
        }
    }

    @Test
    public void tools_call_is_json() throws Exception {
        String json = body(2, "tools/call", "\"name\":\"getWeather\",\"arguments\":{\"location\":\"杭州\"}");

        try (HttpResponse resp = http()
                .header("Mcp-Method", "tools/call")
                .header("MCP-Protocol-Version", VERSION)
                .header("Mcp-Name", "getWeather")
                .bodyOfJson(json).exec("POST")) {
            assertEquals(200, resp.code());

            String text = resp.bodyAsString();
            ONode result = ONode.ofJson(text).get("result");
            assertEquals("complete", result.get("resultType").getString());
            assertTrue(result.get("content").get(0).get("text").getString().contains("杭州"));
        }
    }
}
