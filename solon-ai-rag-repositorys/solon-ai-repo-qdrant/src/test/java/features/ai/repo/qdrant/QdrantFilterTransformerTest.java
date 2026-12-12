package features.ai.repo.qdrant;

import io.qdrant.client.grpc.Common.Condition;
import io.qdrant.client.grpc.Common.FieldCondition;
import io.qdrant.client.grpc.Common.Filter;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.rag.repository.qdrant.FilterTransformer;
import org.noear.solon.expression.snel.ComparisonNode;
import org.noear.solon.expression.snel.ComparisonOp;
import org.noear.solon.expression.snel.ConstantNode;
import org.noear.solon.expression.snel.SnEL;
import org.noear.solon.expression.snel.VariableNode;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 过滤表达式转换测试（不依赖 Qdrant 服务）
 */
public class QdrantFilterTransformerTest {
    private final FilterTransformer transformer = FilterTransformer.getInstance();

    @Test
    public void eqKeepsTheFractionOfADecimalNumber() {
        Filter filter = transformer.transform(SnEL.parse("price == 9.99"));
        FieldCondition field = filter.getMust(0).getField();

        // A decimal must not be truncated to the integer match "price == 9".
        assertFalse(field.hasMatch(), field.toString());
        assertEquals(9.99, field.getRange().getGte(), 0.0);
        assertEquals(9.99, field.getRange().getLte(), 0.0);
    }

    @Test
    public void neqKeepsTheFractionOfADecimalNumber() {
        Filter filter = transformer.transform(SnEL.parse("price != 9.99"));
        Condition excluded = filter.getMust(0).getFilter().getMustNot(0);

        assertFalse(excluded.getField().hasMatch(), excluded.toString());
        assertEquals(9.99, excluded.getField().getRange().getGte(), 0.0);
        assertEquals(9.99, excluded.getField().getRange().getLte(), 0.0);
    }

    @Test
    public void eqOnAWholeNumberStillMatchesExactly() {
        Filter filter = transformer.transform(SnEL.parse("year == 2015"));
        assertEquals(2015L, filter.getMust(0).getField().getMatch().getInteger());

        filter = transformer.transform(SnEL.parse("year == 2015.0"));
        assertEquals(2015L, filter.getMust(0).getField().getMatch().getInteger());
    }

    @Test
    public void inAcceptsDecimalValues() {
        // Long.parseLong("9.5") used to throw NumberFormatException here.
        Filter filter = transformer.transform(listComparison(ComparisonOp.in, 9.5, 2));
        Filter anyOf = filter.getMust(0).getFilter();

        assertEquals(2, anyOf.getShouldCount(), anyOf.toString());
        assertEquals(9.5, anyOf.getShould(0).getField().getRange().getGte(), 0.0);
        assertEquals(9.5, anyOf.getShould(0).getField().getRange().getLte(), 0.0);
        assertEquals(2L, anyOf.getShould(1).getField().getMatch().getInteger());
    }

    @Test
    public void ninAcceptsDecimalValues() {
        Filter filter = transformer.transform(listComparison(ComparisonOp.nin, 9.5, 2));
        Filter noneOf = filter.getMust(0).getFilter();

        assertEquals(2, noneOf.getMustNotCount(), noneOf.toString());
        assertEquals(9.5, noneOf.getMustNot(0).getField().getRange().getGte(), 0.0);
        assertEquals(2L, noneOf.getMustNot(1).getField().getMatch().getInteger());
    }

    @Test
    public void inOnWholeNumbersStillMatchesValues() {
        Filter filter = transformer.transform(listComparison(ComparisonOp.in, 1, 2));
        assertEquals(Arrays.asList(1L, 2L),
                filter.getMust(0).getField().getMatch().getIntegers().getIntegersList());
    }

    private static ComparisonNode listComparison(ComparisonOp op, Object... values) {
        return new ComparisonNode(op, new VariableNode("price"), new ConstantNode(Arrays.asList(values)));
    }
}
