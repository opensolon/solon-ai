package features.ai.talent.gateway.modern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.mcp.McpProtocol;
import org.noear.solon.ai.mcp.client.McpServerParameters;
import org.noear.solon.ai.talents.gateway.McpGatewayTalent;
import org.noear.solon.test.SolonTest;

import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 网关对接真实的新协议（2026-07-28）服务：添加、列工具、call_tool、参数非法附定义；读服务信息不发请求。
 *
 * @author noear
 * @since 4.3
 */
@SolonTest(value = ModernGatewayServerApp.class, args = "--server.port=" + ModernGatewayServerApp.PORT)
public class McpGatewayModernE2eTest {
    private McpGatewayTalent talent;

    @AfterEach
    public void aft() {
        DiscoverCountingFilter.failDiscover = false;
        if (talent != null) {
            for (String name : talent.getMcpServerNames().toArray(new String[0])) {
                talent.removeMcpServer(name);
            }
        }
    }

    private static McpServerParameters remote(String url, String protocol) {
        McpServerParameters params = new McpServerParameters();
        params.setUrl(url);
        params.setProtocol(protocol);
        params.setTimeout(Duration.ofSeconds(10));
        return params;
    }

    private static List<String> names(McpGatewayTalent talent, String server) {
        return talent.getMcpServerTools(server).stream().map(FunctionTool::name).collect(Collectors.toList());
    }

    @Test
    public void auto_negotiates_modern_and_calls_tools() {
        talent = new McpGatewayTalent().retryConfig(1, 100);
        talent.addMcpServer("weather", remote(ModernGatewayServerApp.MODERN_URL, null));

        assertEquals(McpProtocol.MODERN, talent.getMcpServer("weather").getProtocol(), "不填 protocol：自动协商成新协议");
        assertTrue(names(talent, "weather").contains("getWeather"), names(talent, "weather").toString());

        ToolResult ok = talent.callTool("weather", "getWeather", Collections.singletonMap("location", "杭州"));
        assertFalse(ok.isError(), ok.getContent());
        assertEquals("杭州：晴", ok.getContent());

        //工具少（FULL 模式）：直接交付新协议服务的原始工具
        List<String> delivered = talent.getTools(Prompt.of("hi")).stream().map(FunctionTool::name).collect(Collectors.toList());
        assertTrue(delivered.contains("getWeather"), delivered.toString());
    }

    @Test
    public void auto_falls_back_to_legacy() {
        talent = new McpGatewayTalent().retryConfig(1, 100);
        talent.addMcpServer("legacy", remote(ModernGatewayServerApp.LEGACY_URL, null));

        assertEquals(McpProtocol.LEGACY, talent.getMcpServer("legacy").getProtocol());
        assertEquals("北京：晴", talent.callTool("legacy", "getWeather", Collections.singletonMap("location", "北京")).getContent());
    }

    @Test
    public void invalid_params_from_modern_server_carries_schema() {
        talent = new McpGatewayTalent().retryConfig(1, 100);
        talent.addMcpServer("weather", remote(ModernGatewayServerApp.MODERN_URL, McpProtocol.MODERN));

        Map<String, Object> args = new HashMap<>();
        args.put("code", "hz");
        ToolResult bad = talent.callTool("weather", "getWeatherByCode", args);

        assertTrue(bad.isError(), bad.getContent());
        assertTrue(bad.getContent().contains("code must be 6 digits"), bad.getContent());
        //服务端报参数非法（-32602）：附上完整参数定义
        assertTrue(bad.getContent().contains("weather/getWeatherByCode") && bad.getContent().contains("```json"), bad.getContent());

        args.put("code", "330100");
        assertEquals("330100：晴", talent.callTool("weather", "getWeatherByCode", args).getContent());
    }

    @Test
    public void reading_server_info_does_not_send_discover() {
        //discover 失败（如服务端不提供）时，读服务信息不能每次都再发一次请求（指令每轮都要渲染）
        DiscoverCountingFilter.failDiscover = true;
        talent = new McpGatewayTalent().retryConfig(1, 100);
        talent.addMcpServer("weather", remote(ModernGatewayServerApp.MODERN_URL, McpProtocol.MODERN));
        assertTrue(names(talent, "weather").contains("getWeather"), "工具照常可用");

        int afterAdd = DiscoverCountingFilter.DISCOVERS.get();
        for (int i = 0; i < 3; i++) {
            talent.getInstruction(Prompt.of("hi"));
            talent.getMcpServerDescription("weather");
        }

        assertEquals(afterAdd, DiscoverCountingFilter.DISCOVERS.get(), "渲染指令、查描述不发 server/discover");
    }

    @Test
    public void adding_fetches_discover_once() {
        talent = new McpGatewayTalent().retryConfig(1, 100);
        int before = DiscoverCountingFilter.DISCOVERS.get();
        talent.addMcpServer("weather", remote(ModernGatewayServerApp.MODERN_URL, McpProtocol.MODERN));

        for (int i = 0; i < 3; i++) {
            talent.getInstruction(Prompt.of("hi"));
            talent.getMcpServerDescription("weather");
        }

        assertEquals(before + 1, DiscoverCountingFilter.DISCOVERS.get(), "固定新协议：拉工具时取一次服务信息，之后只读已有结果");
    }
}
