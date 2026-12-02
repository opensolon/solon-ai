package features.ai.core;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.ChatOptions;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.talent.Talent;
import org.noear.solon.ai.chat.talent.TalentUtil;

/**
 * 才能按 index 激活（talentAdd(index, talent)）
 */
public class TalentOrderTest {
    private static Talent talent(String name) {
        return new Talent() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description(Prompt prompt) {
                return name;
            }

            @Override
            public String getInstruction(Prompt prompt) {
                return "body-" + name;
            }
        };
    }

    private static String active(ChatOptions options) {
        return TalentUtil.activeTalents(options, Prompt.of("hi"), new StringBuilder()).toString();
    }

    @Test
    public void indexDecidesOrder() {
        ChatOptions options = new ChatOptions()
                .talentAdd(5, talent("C"))
                .talentAdd(1, talent("A"))
                .talentAdd(3, talent("B"));

        String out = active(options);
        int a = out.indexOf("body-A");
        int b = out.indexOf("body-B");
        int c = out.indexOf("body-C");

        Assertions.assertTrue(a >= 0 && a < b && b < c, out);
    }

    @Test
    public void sameIndexKeepsRegistrationOrder() {
        //不带 index 的都是 0，保持注册顺序（与修复前一致）
        ChatOptions options = new ChatOptions()
                .talentAdd(talent("Z"), talent("Y"), talent("X"));

        String out = active(options);
        Assertions.assertTrue(out.indexOf("body-Z") < out.indexOf("body-Y"), out);
        Assertions.assertTrue(out.indexOf("body-Y") < out.indexOf("body-X"), out);
    }

    @Test
    public void negativeIndexGoesFirst() {
        ChatOptions options = new ChatOptions()
                .talentAdd(talent("Normal"))
                .talentAdd(-1, talent("First"));

        String out = active(options);
        Assertions.assertTrue(out.indexOf("body-First") < out.indexOf("body-Normal"), out);
    }
}
