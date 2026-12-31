package features.ai.talents.semantic;

import features.ai.talents.semantic.FinanceCases.Item;
import features.ai.talents.semantic.FinanceCases.Policy;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.talents.semantic.SemanticTalent;
import org.noear.solon.ai.talents.text2sql.Text2SqlTalent;

import java.io.BufferedWriter;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class FinanceSemanticTest {
    @Test
    public void referenceResults() throws Exception {
        Path dir = Files.createDirectories(Paths.get("target", "semantic"));
        try (FinanceCases cases = new FinanceCases();
             BufferedWriter out = Files.newBufferedWriter(dir.resolve("reference.tsv"))) {
            List<Item> items = cases.items();
            assertEquals(54L, items.stream().map(i -> i.question).distinct().count());
            assertEquals(108, items.size());
            check(items, "2026年1月", "5300", "5500");
            check(items, "2026年2月", "800", "1075");
            check(items, "2026年2月王五", "0", "0");
            check(items, "2026年2月上旬", "400", "675");
            check(items, "2026年4月", "170.75", "836.50");
            out.write("policy\tquestion\texpected\tsql\n");
            for (Item item : items) {
                out.write(item.policy + "\t" + item.question + "\t" + item.expected + "\t" + item.sql + "\n");
            }
        }
    }

    private void check(List<Item> items, String scope, String paid, String net) {
        for (Policy policy : Policy.values()) {
            Item item = items.stream().filter(i -> i.policy == policy && i.question.equals(scope + "的销售额是多少元？"))
                    .findFirst().get();
            BigDecimal expected = new BigDecimal(policy == Policy.PAID ? paid : net);
            assertEquals(0, expected.compareTo(item.expected), item.sql + " -> " + item.expected);
        }
    }

    @Test
    public void semanticAndText2Sql() throws Exception {
        try (FinanceCases cases = new FinanceCases()) {
            Text2SqlTalent sql = cases.database();
            for (Item item : cases.items()) {
                if (!item.question.equals("2026年1月的销售额是多少元？")) {
                    continue;
                }
                Prompt prompt = Prompt.of(item.question);
                SemanticTalent semantic = item.policy.semantic();
                semantic.onAttach(prompt);
                sql.onAttach(prompt);
                String instruction = semantic.getInstruction(prompt);
                assertTrue(instruction.contains("销售额") && instruction.contains(item.policy.rule), instruction);
                assertTrue(sql.getInstruction(prompt).contains("total_amount"));
                assertEquals("execute_sql", sql.getTools(prompt).iterator().next().name());
                String result = sql.executeSql(item.sql);
                assertTrue(result.contains(item.policy == Policy.PAID ? "5300" : "5500"), result);
            }
        }
    }
}
