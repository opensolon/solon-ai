package demo.ai.mcp.modern.server;

import org.noear.solon.ai.annotation.PromptMapping;
import org.noear.solon.ai.annotation.ResourceMapping;
import org.noear.solon.ai.annotation.ToolMapping;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.mcp.McpChannel;
import org.noear.solon.ai.mcp.server.annotation.McpServerEndpoint;
import org.noear.solon.annotation.Header;
import org.noear.solon.annotation.Param;

import java.util.Arrays;
import java.util.Collection;

/**
 * 旧协议服务端点示例（与 {@link ModernWeatherTools} 写法相同，只是不声明 protocol）
 *
 * <p>同一个应用可以同时提供新旧两种协议的端点。</p>
 *
 * @author noear
 * @since 4.3
 */
@McpServerEndpoint(name = "legacy-weather", channel = McpChannel.STREAMABLE, mcpEndpoint = "/legacy/mcp")
public class LegacyWeatherTools {

    @ToolMapping(description = "查询天气预报")
    public String getWeather(@Param(description = "城市位置") String location) {
        return location + "：晴，14度";
    }

    @ToolMapping(description = "获取连接请求头 user 的值")
    public String getHeader(@Header("user") String user) {
        return user;
    }

    @ResourceMapping(uri = "config://app-version", description = "获取应用版本号", mimeType = "text/plain")
    public String getAppVersion() {
        return "v4.3.0";
    }

    @PromptMapping(description = "生成关于某个主题的提问")
    public Collection<ChatMessage> askQuestion(@Param(description = "主题") String topic) {
        return Arrays.asList(ChatMessage.ofUser("请解释一下'" + topic + "'的概念？"));
    }
}
