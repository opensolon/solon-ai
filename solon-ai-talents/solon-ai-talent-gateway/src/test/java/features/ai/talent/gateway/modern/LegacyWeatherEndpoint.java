package features.ai.talent.gateway.modern;

import org.noear.solon.ai.annotation.ToolMapping;
import org.noear.solon.ai.mcp.McpChannel;
import org.noear.solon.ai.mcp.server.annotation.McpServerEndpoint;
import org.noear.solon.annotation.Param;

/**
 * 旧协议端点（对照：自动协商回退旧协议）
 *
 * @author noear
 * @since 4.3
 */
@McpServerEndpoint(name = "gw-legacy", channel = McpChannel.STREAMABLE, mcpEndpoint = "/gw/legacy/mcp")
public class LegacyWeatherEndpoint {
    @ToolMapping(description = "查询天气预报")
    public String getWeather(@Param(description = "城市位置") String location) {
        return location + "：晴";
    }
}
