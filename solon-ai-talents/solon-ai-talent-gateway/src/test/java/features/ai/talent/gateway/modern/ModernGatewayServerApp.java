package features.ai.talent.gateway.modern;

import org.noear.solon.Solon;

/**
 * 网关端到端测试用的 MCP 服务（新协议 2026-07-28 与旧协议各一个端点）
 *
 * @author noear
 * @since 4.3
 */
public class ModernGatewayServerApp {
    public static final int PORT = 18096;
    public static final String MODERN_URL = "http://localhost:" + PORT + "/gw/modern/mcp";
    public static final String LEGACY_URL = "http://localhost:" + PORT + "/gw/legacy/mcp";

    public static void main(String[] args) {
        if (Solon.app() != null) {
            if (Solon.app().source() != ModernGatewayServerApp.class) {
                Solon.stopBlock();
            }
        }

        Solon.start(ModernGatewayServerApp.class, args);
    }
}
