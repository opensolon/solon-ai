package features.ai.repo.redis;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.rag.repository.redis.FilterTransformer;
import org.noear.solon.expression.Expression;
import org.noear.solon.expression.snel.SnEL;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Redis 过滤转换器测试（纯转换，不依赖 Redis）
 *
 * <p>回归点：{@code >} 与 {@code >=}、{@code <} 与 {@code <=} 曾渲染成同一个闭区间，
 * 严格比较会把边界值本身也查出来。RediSearch 用 {@code (} 表示开区间端点。</p>
 */
public class RedisFilterTransformerTest {
    private String query(String expression) {
        Expression filter = SnEL.parse(expression);
        return FilterTransformer.getInstance().transform(filter);
    }

    @Test
    public void greaterThanExcludesTheBound() {
        assertEquals("@price:[(10 +inf]", query("price > 10"));
    }

    @Test
    public void greaterThanOrEqualIncludesTheBound() {
        assertEquals("@price:[10 +inf]", query("price >= 10"));
    }

    @Test
    public void lessThanExcludesTheBound() {
        assertEquals("@price:[-inf (10]", query("price < 10"));
    }

    @Test
    public void lessThanOrEqualIncludesTheBound() {
        assertEquals("@price:[-inf 10]", query("price <= 10"));
    }

    @Test
    public void strictBoundsInsideLogicalExpression() {
        assertEquals("(@year:[(2020 +inf] @year:[-inf (2025])", query("year > 2020 AND year < 2025"));
    }

    @Test
    public void eqOnANumberIsAnExactRange() {
        // RediSearch queries NUMERIC fields only by range; "@price:10" is not a numeric match.
        assertEquals("@price:[10 10]", query("price == 10"));
        assertEquals("@price:[9.5 9.5]", query("price == 9.5"));
    }

    @Test
    public void neqOnANumberExcludesTheExactRange() {
        assertEquals("-@price:[10 10]", query("price != 10"));
    }

    @Test
    public void eqOnAStringIsStillATagMatch() {
        assertEquals("@category:{rpc}", query("category == 'rpc'"));
        assertEquals("-@category:{rpc}", query("category != 'rpc'"));
    }
}
