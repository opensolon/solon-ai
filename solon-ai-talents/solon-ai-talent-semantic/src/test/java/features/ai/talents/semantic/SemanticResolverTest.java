package features.ai.talents.semantic;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.talents.semantic.SemanticModel;
import org.noear.solon.ai.talents.semantic.resolve.DefaultSemanticResolver;
import org.noear.solon.ai.talents.semantic.resolve.SemanticContext;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SemanticResolverTest {
    @Test
    void longestMatchOnlyShadowsNestedOccurrences() {
        SemanticModel model = SemanticModel.builder()
                .term("order", t -> t.name("订单"))
                .term("amount", t -> t.name("金额"))
                .term("total", t -> t.name("订单金额")).build();
        DefaultSemanticResolver resolver = new DefaultSemanticResolver(model, 0, 10);

        assertEquals(Collections.singletonList("total"), resolver.search("查看订单金额").getIds());
        assertEquals(Arrays.asList("total", "order"), resolver.resolve("订单金额和订单").getIds());
    }

    @Test
    void nameSubstringIsOnlyASearchFallback() {
        SemanticModel model = SemanticModel.builder()
                .term("total", t -> t.name("累计销售额")).build();
        DefaultSemanticResolver resolver = new DefaultSemanticResolver(model, 0, 10);

        assertEquals(Collections.singletonList("total"), resolver.search("销售").getIds());
        assertTrue(resolver.resolve("销售").getIds().isEmpty());
    }

    @Test
    void englishWordBoundaries() {
        SemanticModel model = SemanticModel.builder().term("id", t -> t.name("编号")).build();
        DefaultSemanticResolver resolver = new DefaultSemanticResolver(model, 0, 10);

        assertTrue(resolver.search("paid id2 user_id id_code").getIds().isEmpty());
        assertEquals(Collections.singletonList("id"), resolver.resolve("paid (ID)").getIds());
    }

    @Test
    void sharedAliasKeepsBothCandidatesAndOneWarning() {
        SemanticModel model = SemanticModel.builder()
                .term("first", t -> t.alias("Sales"))
                .term("second", t -> t.alias("sales")).build();
        SemanticContext hits = new DefaultSemanticResolver(model, 0, 10).resolve("SALES sales");

        assertEquals(Arrays.asList("first", "second"), hits.getIds());
        assertEquals(Collections.singletonList("sales"), hits.getAmbiguities());
    }

    @Test
    void largeVocabulary() {
        SemanticModel.Builder builder = SemanticModel.builder();
        for (int i = 0; i < 10000; i++) {
            String name = "业务词" + i + "项";
            builder.term("term" + i, t -> t.name(name));
        }
        DefaultSemanticResolver resolver = new DefaultSemanticResolver(builder.build(), 0, 10);

        assertEquals(Collections.singletonList("term9999"), resolver.resolve("查询业务词9999项").getIds());
        assertTrue(resolver.resolve("未知词").getIds().isEmpty());
    }
}
