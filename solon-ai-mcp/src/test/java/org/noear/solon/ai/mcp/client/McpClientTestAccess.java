package org.noear.solon.ai.mcp.client;

import io.modelcontextprotocol.modern.client.McpSyncClient;

/**
 * 测试专用：查看 {@link McpClientProvider} 内部实际使用的实现（新旧协议实现均为包内类型）
 *
 * @author noear
 * @since 4.3
 */
public final class McpClientTestAccess {
    public static final String NONE = "none";
    public static final String LEGACY = "legacy-impl";
    public static final String MODERN = "modern-impl";

    private McpClientTestAccess() {
    }

    /**
     * 当前委托的实现类型（不触发协商）：{@link #NONE}、{@link #LEGACY} 或 {@link #MODERN}
     */
    public static String delegateKind(McpClientProvider provider) {
        McpProvider delegate = provider.getDelegate();
        if (delegate instanceof LegacyMcpClientProvider) {
            return LEGACY;
        } else if (delegate instanceof ModernMcpClientProvider) {
            return MODERN;
        } else {
            return NONE;
        }
    }

    /**
     * 新协议的 SDK 客户端（会完成协商；实际不是新协议时抛出）
     */
    public static McpSyncClient modernClient(McpClientProvider provider) {
        McpProvider delegate = provider.resolve();
        if (delegate instanceof ModernMcpClientProvider) {
            return ((ModernMcpClientProvider) delegate).getClient();
        }

        throw new IllegalStateException("Not modern: " + delegate.getProtocol());
    }
}
