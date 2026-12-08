package demo.ai.mcp.modern;

import org.noear.solon.Solon;
import org.noear.solon.annotation.Import;

/**
 * 新旧协议并存的 MCP 服务示例（端口 8083）
 *
 * <ul>
 *     <li>新协议（MCP 2026-07-28）：http://localhost:8083/modern/mcp</li>
 *     <li>旧协议（streamable）：http://localhost:8083/legacy/mcp</li>
 * </ul>
 *
 * @author noear
 * @since 4.3
 */
@Import(profiles = "app-modern-server.yml")
public class ModernServerApp {
    public static void main(String[] args) {
        if (Solon.app() != null) {
            if (Solon.app().source() != ModernServerApp.class) {
                Solon.stopBlock();
            }
        }

        Solon.start(ModernServerApp.class, args);
    }
}
