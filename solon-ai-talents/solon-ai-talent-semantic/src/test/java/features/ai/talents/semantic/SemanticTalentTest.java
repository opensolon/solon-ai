package features.ai.talents.semantic;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.ToolResult;
import java.util.HashMap;
import java.util.Map;
import org.noear.solon.ai.talents.semantic.SemanticMode;
import org.noear.solon.ai.talents.semantic.SemanticModel;
import org.noear.solon.ai.talents.semantic.SemanticTalent;
import org.noear.solon.ai.talents.semantic.resolve.DefaultSemanticResolver;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

public class SemanticTalentTest {
    private final SemanticModel model = SemanticModel.builder()
            .entity("Order", e -> e.name("订单").property("date", p -> p.name("交易日")))
            .entity("Buyer", e -> e.name("买家"))
            .entity("City", e -> e.name("城市"))
            .relation("purchase", r -> r.source("Buyer").target("Order"))
            .relation("location", r -> r.source("Buyer").target("City"))
            .term("paid", t -> t.name("已付").entity("Order").description("status=1"))
            .metric("sales", m -> m.name("销售额").alias("成交额").term("paid").formula("实付合计"))
            .action("send", a -> a.entity("Order").tool("ship_order"))
            .build();

    @Test
    public void glossaryAndFreeze() {
        SemanticTalent talent = new SemanticTalent().term("销售额", "实付合计");
        assertTrue(talent.getInstruction(null).contains("实付合计"));
        assertTrue(talent.getTools(null).isEmpty());
        assertThrows(IllegalStateException.class, () -> talent.term("订单", "交易"));
        assertThrows(IllegalStateException.class, () -> talent.mode(SemanticMode.DYNAMIC));
    }

    @Test
    public void depthAndReferences() {
        DefaultSemanticResolver resolver = new DefaultSemanticResolver(model, 1, 8);
        assertEquals(Arrays.asList("sales", "paid", "Order", "purchase", "Buyer"), resolver.resolve("查询成交额").getIds());
        assertEquals(resolver.resolve("成交额").getIds(), resolver.resolve("ＳＡＬＥＳ").getIds());
        assertTrue(resolver.resolve("交易日").getIds().contains("Buyer"));
        assertFalse(resolver.resolve("unpaid").getIds().contains("paid"));
        assertTrue(new DefaultSemanticResolver(model, 50, 8).resolve("订单").getIds().contains("City"));
        assertEquals(Collections.singletonList("Order"), new DefaultSemanticResolver(model, 2, 1).resolve("订单").getIds());
    }

    @Test
    public void dynamicToolsAndBudget() {
        SemanticTalent t = new SemanticTalent(model).maxContextLength(160);
        Prompt prompt = Prompt.of("销售额");
        assertTrue(t.getInstruction(prompt).length() <= 160);
        assertTrue(t.getInstruction(prompt).contains("semantic_describe"));
        assertEquals(2, t.getTools(prompt).size());
        assertSame(t.getTools(prompt), t.getTools(prompt));
        assertTrue(t.getToolMap().containsKey("semantic_search"));
        assertFalse(t.getToolMap().containsKey("ship_order"));
        assertFalse(t.search("不存在", null).isError());
        assertTrue(t.search("", null).isError());
        assertTrue(t.search("销售额", null).getContent().contains("sales"));
        assertTrue(t.describe("paid", null, null).getContent().contains("status=1"));
        assertTrue(t.describe("absent", null, null).isError());
        assertThrows(IllegalArgumentException.class, () -> new SemanticTalent(model).mode(SemanticMode.FULL).maxContextLength(128).onAttach(prompt));
    }

    @Test
    public void toolBindingAndPagination() throws Throwable {
        String definition = String.join("", Collections.nCopies(200, "分💡"));
        SemanticTalent t = new SemanticTalent().term("销售额", definition).maxContextLength(128);
        FunctionTool search = t.getToolMap().get("semantic_search");
        FunctionTool describe = t.getToolMap().get("semantic_describe");
        assertFalse(describe.inputSchema().contains("__locale"));
        Map<String, Object> args = new HashMap<>();
        args.put("keyword", "销售额");
        assertTrue(search.call(args).getContent().contains("销售额"));
        args.clear();
        args.put("id", "销售额");
        StringBuilder full = new StringBuilder();
        for (int page = 0; page < 10; page++) {
            ToolResult result = describe.call(args);
            assertFalse(result.isError());
            String text = result.getContent();
            assertTrue(text.length() <= 128);
            int marker = text.lastIndexOf("\nnextOffset=");
            if (marker < 0) {
                full.append(text);
                break;
            }
            assertFalse(Character.isHighSurrogate(text.charAt(marker - 1)));
            full.append(text, 0, marker);
            args.put("offset", Integer.valueOf(text.substring(marker + 12)));
        }
        assertTrue(full.toString().contains(definition));
        args.put("offset", -1);
        args.put("__locale", "en");
        assertTrue(describe.call(args).isError());
        assertEquals("Invalid offset", describe.call(args).getContent());
    }

    @Test
    public void ambiguityAndVisibility() {
        SemanticModel view = SemanticModel.builder().term("a", t -> t.alias("收入").description("毛额"))
                .term("b", t -> t.alias("收入").description("净额")).build();
        SemanticTalent t = new SemanticTalent(view).mode(SemanticMode.DYNAMIC);
        String result = t.getInstruction(Prompt.of("收入"));
        assertTrue(result.contains("毛额") && result.contains("净额"));
        assertEquals(Collections.singletonList("收入"), new DefaultSemanticResolver(view, 1, 8).resolve("收入").getAmbiguities());
        assertTrue(t.describe("sales", null, null).isError());
    }

    @Test
    public void parallelRequests() throws Exception {
        SemanticTalent t = new SemanticTalent(model).mode(SemanticMode.DYNAMIC).maxDepth(0);
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<Future<?>> tasks = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                boolean finance = i % 2 == 0;
                tasks.add(pool.submit(() -> {
                    String text = t.getInstruction(Prompt.of(finance ? "成交额" : "城市"));
                    assertEquals(finance, text.contains("status=1"));
                    assertEquals(!finance, text.contains("City"));
                }));
            }
            for (Future<?> task : tasks) task.get();
        } finally {
            pool.shutdownNow();
        }
    }
}
