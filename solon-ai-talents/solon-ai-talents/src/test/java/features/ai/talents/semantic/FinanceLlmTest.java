package features.ai.talents.semantic;

import features.ai.talents.semantic.FinanceCases.Item;
import features.ai.talents.semantic.FinanceCases.Policy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.ChatResponse;

import java.io.BufferedWriter;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** 显式开启后使用支持工具调用的模型。每次独立对话，不把口径标签、参考 SQL 或答案发给模型。 */
@EnabledIfSystemProperty(named = "semantic.live", matches = "true")
public class FinanceLlmTest {
    @Test
    public void compare() throws Exception {
        String url = required("SEMANTIC_API_URL");
        String key = required("SEMANTIC_API_KEY");
        String model = required("SEMANTIC_MODEL");
        int limit = Integer.getInteger("semantic.questions", 54);
        assertTrue(limit > 0 && limit <= 54);
        Path dir = Files.createDirectories(Paths.get("target", "semantic"));
        Path log = Files.createTempFile(dir, "live-", ".tsv");
        System.out.println(log);
        try (FinanceCases cases = new FinanceCases(); BufferedWriter out = Files.newBufferedWriter(log)) {
            List<Item> items = cases.items();
            out.write("model\tarm\tpolicy\tquestion\texpected\tanswer\tstatus\tms\tpromptTokens\ttotalTokens\n");
            for (Policy policy : Policy.values()) {
                for (String arm : new String[]{"A", "B", "C"}) {
                    ChatModel.Builder builder = ChatModel.of(url).apiKey(key).model(model)
                            .defaultTalentAdd(cases.database());
                    if ("B".equals(arm)) {
                        builder.instruction(policy.plain());
                    } else if ("C".equals(arm)) {
                        builder.defaultTalentAdd(policy.semantic());
                    }
                    ChatModel chat = builder.build();
                    int count = 0, hits = 0, errors = 0;
                    for (Item item : items) {
                        if (item.policy != policy || count >= limit) {
                            continue;
                        }
                        count++;
                        long start = System.nanoTime();
                        String answer = "";
                        String status;
                        long input = -1, total = -1;
                        try {
                            ChatResponse response = chat.prompt(item.question + "请调用 execute_sql 查询，最终只输出十进制数字，不带单位或千分位。")
                                    .call();
                            if (response.getError() != null) throw response.getError();
                            if (response.getUsage() != null) {
                                input = response.getUsage().promptTokens();
                                total = response.getUsage().totalTokens();
                            }
                            answer = String.valueOf(response.getContent()).trim();
                            if (new BigDecimal(answer).compareTo(item.expected) == 0) {
                                hits++;
                                status = "correct";
                            } else {
                                status = "wrong";
                            }
                        } catch (NumberFormatException e) {
                            status = "format";
                        } catch (Exception e) {
                            errors++;
                            status = "error:" + e.getClass().getSimpleName();
                        }
                        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                        out.write(model + "\t" + arm + "\t" + policy + "\t" + item.question + "\t" + item.expected
                                + "\t" + answer.replaceAll("[\\t\\r\\n]+", " ") + "\t" + status + "\t" + ms
                                + "\t" + input + "\t" + total + "\n");
                        out.flush();
                    }
                    System.out.printf("%s %s: %d/%d correct, %d errors%n", policy, arm, hits, count, errors);
                    assertTrue(errors < count, "本组全部请求异常，请检查模型配置");
                }
            }
        }
    }

    private String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少环境变量 " + name);
        }
        return value;
    }
}
