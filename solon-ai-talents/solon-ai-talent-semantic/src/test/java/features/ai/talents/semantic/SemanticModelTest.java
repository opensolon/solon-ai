package features.ai.talents.semantic;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.talents.semantic.SemanticModel;
import org.noear.solon.ai.talents.semantic.model.SemanticConcept;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class SemanticModelTest {
    @Test
    void orderedSnapshotAndForwardReferences() {
        SemanticModel.Builder builder = SemanticModel.builder().name("交易").description("业务口径")
                .metric("count", m -> m.name("订单数").entity("Order").term("paid")
                        .formula("COUNT(id)").grain("day").timeField("Order.id").unit("笔"))
                .entity("Order", e -> e.name("订单").alias("单据").metadata("owner", "销售")
                        .property("id", p -> p.name("编号").type("int").value(0, "未知")))
                .term("paid", t -> t.name("已支付").entity("Order"))
                .entity("User", e -> e.name("用户"))
                .relation("owns", r -> r.source("User").target("Order").cardinality("1:N").inverseName("归属"))
                .action("cancel", a -> a.entity("Order").tool("cancelOrder").precondition("未支付").effect("关闭"));
        SemanticModel model = builder.build();
        builder.term("extra", t -> t.name("其他"));
        Map<String, SemanticConcept> items = model.getConcepts();
        assertEquals(Arrays.asList("count", "Order", "paid", "User", "owns", "cancel"), new ArrayList<>(items.keySet()));
        assertEquals(Arrays.asList("Order", "paid"), new ArrayList<>(items.get("count").getReferences()));
        assertEquals(Arrays.asList("User", "Order"), new ArrayList<>(items.get("owns").getReferences()));
        assertEquals("COUNT(id)", items.get("count").getDetails().get("formula"));
        assertEquals("归属", items.get("owns").getDetails().get("inverseName"));
        assertTrue(items.get("cancel").getProperties().isEmpty());
        SemanticConcept order = items.get("Order");
        assertEquals("销售", order.getDetails().get("metadata.owner"));
        SemanticConcept property = order.getProperties().iterator().next();
        assertEquals("property", property.getKind());
        assertEquals("未知", property.getDetails().get("value.0"));
        assertThrows(UnsupportedOperationException.class, items::clear);
        assertThrows(UnsupportedOperationException.class, order.getProperties()::clear);
        assertThrows(UnsupportedOperationException.class, property.getDetails()::clear);
        assertThrows(UnsupportedOperationException.class, order.getAliases()::clear);
        assertThrows(UnsupportedOperationException.class, items.get("count").getReferences()::clear);
    }

    @Test
    void ambiguityIsOnlyAWarning() {
        SemanticModel model = SemanticModel.builder()
                .term("a", t -> t.name("收入").alias("Sales"))
                .term("b", t -> t.name("sales")).build();
        assertEquals("default", model.getName());
        assertEquals(1, model.getWarnings().size());
        assertTrue(model.getConcepts().get("a").getReferences().isEmpty());
    }

    @Test
    void rejectsDuplicatesAndMissingFields() {
        assertThrows(IllegalArgumentException.class, () -> SemanticModel.builder()
                .entity("A", e -> {}).term("A", t -> {}).build());
        assertThrows(IllegalArgumentException.class, () -> SemanticModel.builder()
                .entity("A", e -> e.property("x", p -> {}).property("x", p -> {})).build());
        assertThrows(IllegalArgumentException.class, () -> SemanticModel.builder().term(" ", t -> {}).build());
        assertThrows(IllegalArgumentException.class, () -> SemanticModel.builder().metric("M", m -> {}).build());
        assertThrows(IllegalArgumentException.class, () -> new SemanticConcept.Action("A").entity("E").build());
        assertThrows(IllegalArgumentException.class, () -> new SemanticConcept.Action("A").tool("run").build());
        assertThrows(IllegalArgumentException.class, () -> new SemanticConcept.Relation("R").source("E").build());
        assertThrows(IllegalArgumentException.class, () -> new SemanticConcept.Relation("R").target("E").build());
        assertThrows(IllegalArgumentException.class, () -> new SemanticConcept.Term("T").alias((String[]) null));
        assertThrows(IllegalArgumentException.class, () -> new SemanticConcept.Metric("M").dependsOn((String[]) null));
    }

    @Test
    void timeFieldReferencesItsOwner() {
        SemanticModel model = SemanticModel.builder()
                .metric("M", m -> m.formula("1").timeField("sales.Order.created"))
                .entity("sales.Order", e -> e.property("created", p -> p.type("date"))).build();
        assertEquals(Arrays.asList("sales.Order"), new ArrayList<>(model.getConcepts().get("M").getReferences()));

        assertThrows(IllegalArgumentException.class, () -> SemanticModel.builder()
                .entity("A", e -> {}).entity("B", e -> e.property("created", p -> {}))
                .metric("M", m -> m.formula("1").timeField("B.created").entity("A")).build());
        for (String field : Arrays.asList("created", ".created", "A.", "A .created", "A. created")) {
            assertThrows(IllegalArgumentException.class, () -> new SemanticConcept.Metric("M").timeField(field));
        }
    }

    @Test
    void rejectsInvalidReferencesAndCycles() {
        assertThrows(IllegalArgumentException.class, () -> SemanticModel.builder().term("T", t -> t.entity("E")).build());
        assertThrows(IllegalArgumentException.class, () -> SemanticModel.builder().entity("E", e -> {})
                .metric("M", m -> m.formula("1").term("E")).build());
        assertThrows(IllegalArgumentException.class, () -> SemanticModel.builder().entity("E", e -> {})
                .metric("M", m -> m.formula("1").timeField("E.missing")).build());
        assertThrows(IllegalArgumentException.class, () -> SemanticModel.builder()
                .metric("M", m -> m.formula("X").dependsOn("X")).build());
        IllegalArgumentException cycle = assertThrows(IllegalArgumentException.class, () -> SemanticModel.builder()
                .metric("A", m -> m.formula("B").dependsOn("B"))
                .metric("B", m -> m.formula("A").dependsOn("A")).build());
        assertTrue(cycle.getMessage().contains("A -> B -> A"));
    }
}
