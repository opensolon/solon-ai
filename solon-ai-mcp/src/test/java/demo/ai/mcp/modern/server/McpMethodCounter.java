package demo.ai.mcp.modern.server;

import org.noear.solon.annotation.Component;
import org.noear.solon.core.handle.Context;
import org.noear.solon.core.handle.Filter;
import org.noear.solon.core.handle.FilterChain;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 测试辅助：按 Mcp-Method 请求头统计新协议请求（新协议的请求都带这个头）
 *
 * @author noear
 * @since 4.3
 */
@Component
public class McpMethodCounter implements Filter {
    private static final Map<String, AtomicInteger> COUNTS = new ConcurrentHashMap<>();

    public static int count(String method) {
        AtomicInteger n = COUNTS.get(method);
        return n == null ? 0 : n.get();
    }

    @Override
    public void doFilter(Context ctx, FilterChain chain) throws Throwable {
        String method = ctx.header("Mcp-Method");
        if (method != null) {
            COUNTS.computeIfAbsent(method, k -> new AtomicInteger()).incrementAndGet();
        }

        chain.doFilter(ctx);
    }
}
