package features.ai.repo.chroma;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.rag.repository.chroma.FilterTransformer;
import org.noear.solon.expression.snel.SnEL;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Chroma 过滤转换器测试（纯转换，不依赖 Chroma）
 *
 * <p>回归点：NOT 曾被渲染成 {@code {"$not": ...}}，而 Chroma 的 where 只支持 $and / $or，
 * 带 NOT 的过滤会被 Chroma 拒绝。现在取反被下推到比较操作符上。</p>
 */
public class ChromaFilterTransformerTest {
    private Map<String, Object> where(String expression) {
        return FilterTransformer.getInstance().transform(SnEL.parse(expression));
    }

    private static Map<String, Object> map(String key, Object value) {
        Map<String, Object> m = new HashMap<>();
        m.put(key, value);
        return m;
    }

    @Test
    public void comparisonIsUnchanged() {
        assertEquals(map("year", map("$gt", 2020)), where("year > 2020"));
        assertEquals(map("title", "solon"), where("title == 'solon'"));
    }

    @Test
    public void notOfComparisonUsesTheInverseOperator() {
        assertEquals(map("year", map("$lte", 2020)), where("NOT (year > 2020)"));
        assertEquals(map("year", map("$gt", 2020)), where("NOT (year <= 2020)"));
        assertEquals(map("title", map("$ne", "solon")), where("NOT (title == 'solon')"));
    }

    @Test
    public void notOfInUsesNin() {
        assertEquals(map("tag", map("$nin", Arrays.asList("a", "b"))), where("NOT (tag IN ['a', 'b'])"));
    }

    @Test
    public void notOfAndAppliesDeMorgan() {
        Map<String, Object> expected = map("$or", Arrays.asList(
                map("year", map("$lt", 2020)),
                map("title", map("$ne", "solon"))));
        assertEquals(expected, where("NOT (year >= 2020 AND title == 'solon')"));
    }

    @Test
    public void nestedNotOfOrAppliesDeMorgan() {
        Map<String, Object> expected = map("$and", Arrays.asList(
                map("year", map("$lte", 2020)),
                map("title", map("$eq", "solon"))));
        assertEquals(expected, where("NOT (year > 2020 OR NOT (title == 'solon'))"));
    }
}
