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
     * 当前委托的实现是否已关闭（没有委托时返回 false；未关闭的旧协议实现会因此建立连接）
     */
    public static boolean delegateClosed(McpClientProvider provider) {
        McpProvider delegate = provider.getDelegate();
        try {
            if (delegate instanceof LegacyMcpClientProvider) {
                ((LegacyMcpClientProvider) delegate).getClient();
            } else if (delegate instanceof ModernMcpClientProvider) {
                ((ModernMcpClientProvider) delegate).getClient();
            }
            return false;
        } catch (IllegalStateException e) {
            return true;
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
