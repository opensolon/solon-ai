package features.ai.talents.memory.i18n;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.i18n.AiI18n;
import org.noear.solon.ai.i18n.testkit.GoldenFiles;
import org.noear.solon.ai.talents.memory.MemoryTalent;

import java.util.Locale;

/**
 * 没有请求语言的入口跟随默认语言；本才能不提供任何工具
 */
public class MemoryI18nScenarioTest {
    @AfterEach
    public void restore() {
        AiI18n.setDefaultLocale(Locale.CHINESE);
    }

    @Test
    public void testDefaultLocaleEn() throws Exception {
        AiI18n.setDefaultLocale(Locale.ENGLISH);
        MemoryTalent talent = new MemoryTalent(MemoryRenderGoldenTest.workspace(), MemoryRenderGoldenTest.user());

        GoldenFiles.verify("memory_description_en", talent.description(null));
        GoldenFiles.verify("memory_instruction_both_en", talent.getInstruction(Prompt.of("hi")));
    }

    @Test
    public void testDefaultLocaleZh() throws Exception {
        MemoryTalent talent = new MemoryTalent(MemoryRenderGoldenTest.workspace(), MemoryRenderGoldenTest.user());

        GoldenFiles.verify("memory_description_zh", talent.description(null));
        GoldenFiles.verify("memory_instruction_both_zh", talent.getInstruction(Prompt.of("hi")));
    }

    @Test
    public void testNoTools() throws Exception {
        MemoryTalent talent = new MemoryTalent(MemoryRenderGoldenTest.workspace(), null);
        Assertions.assertTrue(talent.getToolAry().isEmpty());
        Assertions.assertNull(new MemoryTalent(null, null).getInstruction(Prompt.of("hi")));
    }
}
