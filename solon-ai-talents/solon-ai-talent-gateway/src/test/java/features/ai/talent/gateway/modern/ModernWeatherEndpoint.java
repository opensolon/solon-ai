package features.ai.talent.gateway.modern;

import io.modelcontextprotocol.modern.McpException;
import org.noear.solon.ai.annotation.ToolMapping;
import org.noear.solon.ai.mcp.McpChannel;
import org.noear.solon.ai.mcp.McpProtocol;
import org.noear.solon.ai.mcp.server.annotation.McpServerEndpoint;
import org.noear.solon.annotation.Param;

/**
 * 新协议（2026-07-28）端点
 *
 * @author noear
 * @since 4.3
 */
@McpServerEndpoint(name = "gw-modern", channel = McpChannel.STREAMABLE, protocol = McpProtocol.MODERN,
        mcpEndpoint = "/gw/modern/mcp")
public class ModernWeatherEndpoint {
    @ToolMapping(description = "查询天气预报")
    public String getWeather(@Param(description = "城市位置") String location) {
        return location + "：晴";
    }

    @ToolMapping(description = "按城市编码查询天气")
    public String getWeatherByCode(@Param(description = "城市编码（6 位数字）") String code) {
        if (code == null || code.matches("\\d{6}") == false) {
            //服务端明确报「参数非法」（JSON-RPC -32602）
            throw McpException.invalidParams("code must be 6 digits");
        }
        return code + "：晴";
    }
}
