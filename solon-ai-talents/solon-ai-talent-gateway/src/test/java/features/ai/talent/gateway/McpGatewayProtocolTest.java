/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package features.ai.talent.gateway;

import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.FunctionToolDesc;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.mcp.McpProtocol;
import org.noear.solon.ai.mcp.client.McpClientProperties;
import org.noear.solon.ai.mcp.client.McpClientProvider;
import org.noear.solon.ai.mcp.client.McpServerParameters;
import org.noear.solon.ai.talents.gateway.McpGatewayTalent;

import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 网关与协议：mcpServers 配置不填 protocol 即自动协商；显式协议按配置创建；新协议服务的描述取自 instructions。
 */
public class McpGatewayProtocolTest {

    /**
     * 模拟说新协议的服务：没有 serverInfo，只有 server/discover 的 instructions
     */
    static class ModernLikeProvider extends McpClientProvider {
        private final List<FunctionTool> tools;

        ModernLikeProvider(List<FunctionTool> tools) {
            super(new McpClientProperties().then(p -> p.setUrl("http://127.0.0.1:1/mcp")));
            this.tools = tools;
        }

        @Override
        public McpSchema.Implementation getServerInfo() {
            return null;
        }

        @Override
        public String getServerInstructions() {
            return "新协议天气服务。提供预报与预警。";
        }

        @Override
        public Collection<FunctionTool> getToolsActivated() {
            return tools;
        }

        @Override
        public void close() {
        }
    }

    private static FunctionTool tool(String name) {
        return new FunctionToolDesc(name)
                .description(name)
                .inputSchema("{\"type\":\"object\",\"properties\":{}}")
                .doHandle(args -> ToolResult.success("ok:" + name));
    }

    private static McpServerParameters remote(String protocol) {
        McpServerParameters params = new McpServerParameters();
        params.setUrl("http://127.0.0.1:1/mcp");
        params.setProtocol(protocol);
        params.setEnabled(false);
        return params;
    }

    @Test
    void parametersDefaultToAutoNegotiation() {
        McpGatewayTalent talent = new McpGatewayTalent();

        talent.addMcpServer("remote", remote(null));
        McpClientProvider auto = talent.getMcpServer("remote");
        assertEquals(McpProtocol.AUTO, auto.getProtocolMode(), "protocol 不填即自动协商");
        assertNull(auto.getProtocol(), "停用时只登记、不协商");

        talent.addMcpServer("pinned-legacy", remote(McpProtocol.LEGACY));
        assertEquals(McpProtocol.LEGACY, talent.getMcpServer("pinned-legacy").getProtocol(), "显式协议在构建时确定");

        talent.addMcpServer("pinned-modern", remote(McpProtocol.MODERN));
        assertEquals(McpProtocol.MODERN, talent.getMcpServer("pinned-modern").getProtocol());

        talent.addMcpServer("bad", remote("v9"));
        assertNull(talent.getMcpServer("bad"), "无法识别的 protocol：创建失败，不登记");
    }

    /**
     * 只接受连接、从不答复的服务（记录连接数）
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
    void disabledModernServerDescriptionDoesNotConnect() throws Exception {
        //停用的服务只登记：查描述不应为此连接服务端（固定新协议时客户端在构建时就已创建）
        AtomicInteger accepted = new AtomicInteger();
        try (ServerSocket silent = silentServer(accepted)) {
            McpServerParameters params = new McpServerParameters();
            params.setUrl("http://localhost:" + silent.getLocalPort() + "/mcp");
            params.setProtocol(McpProtocol.MODERN);
            params.setTimeout(Duration.ofSeconds(2));
            params.setEnabled(false);

            McpGatewayTalent talent = new McpGatewayTalent();
            talent.addMcpServer("off", params);
            try {
                long start = System.currentTimeMillis();
                assertNull(talent.getMcpServerDescription("off"));
                assertTrue(System.currentTimeMillis() - start < 1000, "不应等待服务端超时");
                Thread.sleep(200);
                assertEquals(0, accepted.get(), "不应连接服务端");
            } finally {
                talent.removeMcpServer("off");
            }
        }
    }

    @Test
    void modernServerDescriptionFromInstructions() throws Throwable {
        McpGatewayTalent talent = new McpGatewayTalent();
        talent.addMcpServer("weather", new ModernLikeProvider(Collections.singletonList(tool("forecast"))));

        assertEquals(1, talent.getMcpServerTools("weather").size());
        assertEquals("ok:forecast", talent.callTool("weather", "forecast", new HashMap<>()).getContent());
        // 新协议没有 serverInfo：描述取 instructions 的第一句
        assertEquals("新协议天气服务。", talent.getMcpServerDescription("weather"));
    }
}
