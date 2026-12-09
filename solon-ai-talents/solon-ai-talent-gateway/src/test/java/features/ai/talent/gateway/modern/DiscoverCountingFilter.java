package features.ai.talent.gateway.modern;

import org.noear.solon.annotation.Component;
import org.noear.solon.core.handle.Context;
import org.noear.solon.core.handle.Filter;
import org.noear.solon.core.handle.FilterChain;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 统计新协议的 server/discover 请求（新协议请求都带 Mcp-Method 头）；可让 discover 失败（HTTP 500）
 *
 * @author noear
 * @since 4.3
 */
@Component
public class DiscoverCountingFilter implements Filter {
    public static final AtomicInteger DISCOVERS = new AtomicInteger();
    public static volatile boolean failDiscover;

    @Override
    public void doFilter(Context ctx, FilterChain chain) throws Throwable {
        if ("server/discover".equals(ctx.header("Mcp-Method"))) {
            DISCOVERS.incrementAndGet();
            if (failDiscover) {
                ctx.status(500);
                ctx.output("discover disabled for test");
                return;
            }
        }

        chain.doFilter(ctx);
    }
}
