package lab.ai.mcp.client;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.mcp.McpProtocol;
import org.noear.solon.ai.mcp.client.McpClientProviders;
import org.noear.solon.ai.mcp.client.McpClientProvider;
import org.noear.solon.ai.mcp.client.McpServerParameters;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 自动协商的 stdio 回退（实验：依赖本机的 demo jar 与 npx 缓存，不进常规回归）
 *
 * @author noear
 * @since 4.3
 */
public class AutoStdioLabTest {
    @Test
    public void stdio_jar_falls_back_to_legacy() throws Exception {
        McpServerParameters params = new McpServerParameters();
        params.setCommand("java");
        params.setArgs(Arrays.asList("-jar", System.getProperty("user.home") + "/Documents/demo-mcp-stdio/target/demo-mcp-stdio.jar"));
        params.setTimeout(Duration.ofSeconds(60));

        McpClientProvider provider = McpClientProviders.fromMcpServer(params);
        try {
            long start = System.currentTimeMillis();
            String text = provider.callTool("get_weather", Collections.singletonMap("location", "杭州")).getContent();
            System.out.println("cost=" + (System.currentTimeMillis() - start) + "ms, protocol=" + provider.getProtocol() + ", text=" + text);
            assertEquals(McpProtocol.LEGACY, provider.getProtocol());
            assertEquals("晴，14度", text);
        } finally {
            provider.close();
        }
    }

    @Test
    public void stdio_npx_falls_back_to_legacy() throws Exception {
        McpServerParameters params = new McpServerParameters();
        params.setCommand("npx");
        params.setArgs(Arrays.asList("-y", "@modelcontextprotocol/server-everything"));
        params.setTimeout(Duration.ofSeconds(120));

        McpClientProvider provider = McpClientProviders.fromMcpServer(params);
        try {
            long start = System.currentTimeMillis();
            Collection<FunctionTool> tools = provider.getTools();
            System.out.println("cost=" + (System.currentTimeMillis() - start) + "ms, protocol=" + provider.getProtocol() + ", tools=" + tools.size());
            assertNotNull(provider.getProtocol());
            assertFalse(tools.isEmpty());
        } finally {
            provider.close();
        }
    }
}
