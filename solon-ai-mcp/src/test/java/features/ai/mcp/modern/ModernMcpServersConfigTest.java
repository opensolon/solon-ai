package features.ai.mcp.modern;

import demo.ai.mcp.modern.ModernServerApp;
import org.junit.jupiter.api.Test;
import org.noear.snack4.ONode;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.mcp.client.McpClientProviders;
import org.noear.solon.test.SolonTest;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * mcpServers 配置中通过 protocol 选择新旧协议
 *
 * @author noear
 * @since 4.3
 */
@SolonTest(ModernServerApp.class)
public class ModernMcpServersConfigTest {
    @Test
    public void mixed_protocols() throws Exception {
        String json = "{\"mcpServers\": {" +
                "\"weather-modern\": {\"type\": \"streamable\", \"protocol\": \"modern\", \"url\": \"http://localhost:8083/modern/mcp\"}," +
                "\"weather-legacy\": {\"type\": \"streamable\", \"url\": \"http://localhost:8083/legacy/mcp\"}" +
                "}}";

        try (McpClientProviders providers = McpClientProviders.fromMcpServers(ONode.ofJson(json))) {
            assertEquals(2, providers.size());
            assertNotNull(providers.getProvider("weather-modern"));
            assertNotNull(providers.getProvider("weather-legacy"));

            Collection<FunctionTool> tools = providers.getTools();
            List<String> names = tools.stream().map(FunctionTool::name).collect(Collectors.toList());

            //modern 端点 4 个工具 + legacy 端点 2 个工具
            assertEquals(6, names.size(), names.toString());
            assertTrue(names.contains("bookTable"), names.toString());

            //显式 modern；不填 protocol 的 legacy 端点经自动协商回退旧协议
            assertEquals("modern", providers.getProvider("weather-modern").getProtocol());
            assertEquals("legacy", providers.getProvider("weather-legacy").getProtocol());

            String text = providers.getProvider("weather-modern")
                    .callTool("getWeather", Collections.singletonMap("location", "上海"))
                    .getContent();
            assertTrue(text.contains("上海"), text);
        }
    }
}
