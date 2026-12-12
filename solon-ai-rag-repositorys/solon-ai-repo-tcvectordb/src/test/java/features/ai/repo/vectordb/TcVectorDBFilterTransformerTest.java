package features.ai.repo.vectordb;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.rag.repository.tcvectordb.FilterTransformer;
import org.noear.solon.expression.snel.SnEL;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * TcVectorDB 过滤转换器测试（纯转换，不依赖 TcVectorDB）
 *
 * <p>回归点：逻辑表达式只在缓冲区非空时才加括号，最左侧的子表达式因此丢了括号，
 * {@code (a OR b) AND c} 被渲染成 {@code a or b and c}，按 and 优先于 or 的规则
 * 实际变成了 {@code a or (b and c)}。</p>
 */
public class TcVectorDBFilterTransformerTest {
    private String cond(String expression) {
        return FilterTransformer.getInstance().transform(SnEL.parse(expression)).getCond();
    }

    @Test
    public void singleComparison() {
        assertEquals("year > 2020", cond("year > 2020"));
    }

    @Test
    public void topLevelLogicalExpressionHasNoParentheses() {
        assertEquals("year > 2020 and type = \"doc\"", cond("year > 2020 AND type == 'doc'"));
    }

    @Test
    public void leftOrUnderAndKeepsItsParentheses() {
        assertEquals("(type = \"a\" or type = \"b\") and year > 2020",
                cond("(type == 'a' OR type == 'b') AND year > 2020"));
    }

    @Test
    public void rightOrUnderAndKeepsItsParentheses() {
        assertEquals("year > 2020 and (type = \"a\" or type = \"b\")",
                cond("year > 2020 AND (type == 'a' OR type == 'b')"));
    }
}
