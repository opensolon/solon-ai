package demo.ai.mcp.modern.server;

import io.modelcontextprotocol.modern.McpSchema.CallToolOutcome;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest;
import io.modelcontextprotocol.modern.McpSchema.ElicitResult;
import io.modelcontextprotocol.modern.McpSchema.InputRequiredResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import org.noear.solon.ai.annotation.PromptMapping;
import org.noear.solon.ai.annotation.ResourceMapping;
import org.noear.solon.ai.annotation.ToolMapping;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.mcp.McpChannel;
import org.noear.solon.ai.mcp.McpProtocol;
import org.noear.solon.ai.mcp.server.McpModernRequests;
import org.noear.solon.ai.mcp.server.annotation.McpServerEndpoint;
import org.noear.solon.annotation.Header;
import org.noear.solon.annotation.Param;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * 新协议（MCP 2026-07-28）服务端点示例
 *
 * <p>与旧协议的写法完全一样（@ToolMapping / @ResourceMapping / @PromptMapping），只是多了 protocol = MODERN。
 * 新协议专属能力（多轮往返、请求上下文）通过 {@link McpModernRequests} 使用。</p>
 *
 * @author noear
 * @since 4.3
 */
@McpServerEndpoint(name = "modern-weather",
        channel = McpChannel.STREAMABLE,
        protocol = McpProtocol.MODERN,
        mcpEndpoint = "/modern/mcp",
        requestStateSecret = "${demo.mcp.requestStateSecret}")
public class ModernWeatherTools {

    @ToolMapping(description = "查询天气预报")
    public String getWeather(@Param(description = "城市位置") String location) {
        return location + "：晴，14度";
    }

    @ToolMapping(description = "获取连接请求头 user 的值")
    public String getHeader(@Header("user") String user) {
        return user;
    }

    @ToolMapping(description = "查看本次请求的协议版本（新协议专属）")
    public String protocolInfo() {
        McpRequestContext ctx = McpModernRequests.requestContext();
        return ctx == null ? "legacy" : ctx.protocolVersion();
    }

    /**
     * 多轮往返（MRTR）：服务端不再主动向客户端发请求，而是返回 InputRequiredResult，
     * 客户端（由 elicitation 处理器）收集答复后，带着答复重发同一请求。
     */
    @ToolMapping(description = "预订餐桌（需要用户确认）")
    public CallToolOutcome bookTable(@Param(description = "人数") int guests) {
        ElicitResult confirm = McpModernRequests.inputResponse("confirm", ElicitResult.class);

        if (confirm == null) {
            //首轮：请求用户确认
            Map<String, Object> schema = new HashMap<>();
            schema.put("type", "object");
            schema.put("properties", Collections.singletonMap("ok", Collections.singletonMap("type", "boolean")));

            return InputRequiredResult.builder()
                    .elicit("confirm", ElicitFormRequest.builder("确认预订 " + guests + " 人的餐桌？", schema).build())
                    .requestState("guests=" + guests)
                    .build();
        }

        //重试轮：读取答复（requestState 已被服务端验签）
        boolean booked = confirm.action() == ElicitResult.Action.ACCEPT
                && confirm.content() != null
                && Boolean.TRUE.equals(confirm.content().get("ok"));

        String text = booked ? ("已预订 " + guests + " 人（" + McpModernRequests.requestState() + "）") : "未预订";

        return CallToolResult.builder()
                .addContent(TextContent.builder(text).build())
                .build();
    }

    @ResourceMapping(uri = "config://app-version", description = "获取应用版本号", mimeType = "text/plain")
    public String getAppVersion() {
        return "v4.3.0";
    }

    @ResourceMapping(uri = "weather://cities/{city}", description = "按城市读取天气")
    public String getCityWeather(String city) {
        return city + "：多云";
    }

    @PromptMapping(description = "生成关于某个主题的提问")
    public Collection<ChatMessage> askQuestion(@Param(description = "主题") String topic) {
        return Arrays.asList(ChatMessage.ofUser("请解释一下'" + topic + "'的概念？"));
    }
}
