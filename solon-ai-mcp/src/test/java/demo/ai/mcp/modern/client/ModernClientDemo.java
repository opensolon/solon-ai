package demo.ai.mcp.modern.client;

import demo.ai.mcp.llm.LlmUtil;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.ElicitResult;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.SubscriptionEvent;
import io.modelcontextprotocol.modern.client.transport.WebRxModernClientTransport;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.mcp.McpProtocol;
import org.noear.solon.ai.mcp.client.McpClientProvider;

import java.util.Collections;

/**
 * 新协议（MCP 2026-07-28）客户端示例（先启动 {@link demo.ai.mcp.modern.ModernServerApp}）
 *
 * @author noear
 * @since 4.3
 */
public class ModernClientDemo {
    static final String URL = "http://localhost:8083/modern/mcp";

    public static void main(String[] args) throws Exception {
        demo1_provider();
        demo2_sdk_client();
        demo3_listen();
    }

    /**
     * 用法1：McpClientProvider（可直接给 ChatModel 当工具源；不写 protocol 时自动协商，这里固定新协议）
     */
    static void demo1_provider() throws Exception {
        McpClientProvider mcpClient = McpClientProvider.builder()
                .url(URL)
                .protocol(McpProtocol.MODERN)
                .header("user", "noear")
                //服务端需要用户确认时（多轮往返），由该处理器回答
                .formElicitation(request -> {
                    System.out.println("服务端请求确认：" + request.message());
                    return ElicitResult.accept(Collections.singletonMap("ok", true));
                })
                .build();

        try {
            System.out.println(mcpClient.callTool("getWeather", Collections.singletonMap("location", "杭州")).getContent());
            System.out.println(mcpClient.callTool("bookTable", Collections.singletonMap("guests", 4)).getContent());
            System.out.println(mcpClient.readResource("config://app-version").getContent());

            //作为 ChatModel 的工具源（需要配置可用的大模型，见 LlmUtil）
            ChatModel chatModel = LlmUtil.getChatModel()
                    .defaultToolAdd(mcpClient)
                    .build();

            String answer = chatModel.prompt("杭州今天天气怎么样？要求用 tool 查")
                    .call()
                    .getMessage()
                    .getContent();

            System.out.println(answer);
        } finally {
            mcpClient.close();
        }
    }

    /**
     * 用法2：直接使用 SDK 的新协议客户端（传输用 Solon 版 WebRxModernClientTransport）
     */
    static void demo2_sdk_client() {
        WebRxModernClientTransport transport = WebRxModernClientTransport.builder(URL)
                //每次请求前调用（可按调用身份添加鉴权头）
                .requestCustomizer((http, request, context) -> http.header("user", String.valueOf(context.get("user"))))
                .build();

        McpSyncClient client = McpClient.sync(transport)
                .transportContextProvider(() -> McpTransportContext.create(Collections.singletonMap("user", "noear")))
                .build();

        for (Tool tool : client.listTools().list().tools()) {
            System.out.println("tool: " + tool.name());
        }

        CallToolResult result = client.tool("getHeader").call();
        System.out.println(result.content());
    }

    /**
     * 用法3：监听服务端变更（subscriptions/listen）
     */
    static void demo3_listen() throws InterruptedException {
        McpClientProvider mcpClient = McpClientProvider.builder()
                .url(URL)
                .listen(true)
                .changeListener(event -> {
                    if (event instanceof SubscriptionEvent.ToolsListChanged) {
                        System.out.println("服务端工具列表变了（本地缓存已自动失效）");
                    }
                })
                .build();

        //自动协商（第一次使用时完成）；listen 只在实际使用新协议时生效
        mcpClient.getTools();

        try {
            Thread.sleep(3000);
        } finally {
            mcpClient.close();
        }
    }
}
