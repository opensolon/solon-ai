package org.noear.solon.ai.harness.command.builtin;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.harness.i18n.HarnessI18nKeys;
import org.noear.solon.ai.i18n.testkit.FrozenMessages;

import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * /init：只声明任务意图（生成或更新工作区根目录的 AGENTS.md），参数作为侧重点带进提示词；不碰会话，不出回执。
 *
 * <p>文案按冻结快照逐字比对（已登记到 {@code HarnessI18nCoverageTest.SUITES}）。</p>
 */
public class InitCommandTest {
    private final InitCommand command = new InitCommand();

    @Test
    public void declaresAgentTaskWithoutArgs() {
        for (Locale l : Arrays.asList(Locale.ENGLISH, Locale.CHINESE)) {
            Fakes.StubContext ctx = new Fakes.StubContext(Fakes.newSession(), Collections.emptyList()).locale(l);

            command.execute(null, ctx.in(), ctx);

            assertNotNull(ctx.getAgentTaskIntent(), "声明任务意图");
            FrozenMessages m = FrozenMessages.of(l);
            assertEquals(m.fmt(HarnessI18nKeys.COMMAND_INIT_PROMPT, "args", m.get(HarnessI18nKeys.COMMAND_INIT_NO_ARGS)),
                    ctx.getAgentTaskIntent().getPrompt(), "没带参数时侧重点给占位: " + l);
            assertNull(ctx.getAgentTaskIntent().getModel(), "模型沿用会话");
            assertTrue(ctx.out.isEmpty(), "不出回执");
        }
    }

    @Test
    public void argsBecomeFocusInPrompt() {
        Fakes.StubContext ctx = new Fakes.StubContext(Fakes.newSession(), Arrays.asList("侧重", "测试规范")).locale(Locale.CHINESE);

        command.execute(null, ctx.in(), ctx);

        String prompt = ctx.getAgentTaskIntent().getPrompt();
        assertEquals(FrozenMessages.of(Locale.CHINESE).fmt(HarnessI18nKeys.COMMAND_INIT_PROMPT, "args", "侧重 测试规范"), prompt);
        assertTrue(prompt.startsWith("生成或更新工作区根目录的 `AGENTS.md`。"), prompt);
        assertFalse(prompt.contains("{args}"), "占位符已替换");
    }

    @Test
    public void metadata() {
        assertEquals("init", command.name());
        assertFalse(command.requiresSession(), "只声明意图，无会话时走临时会话");
        for (Locale l : Arrays.asList(Locale.ENGLISH, Locale.CHINESE)) {
            assertEquals(FrozenMessages.of(l).get(HarnessI18nKeys.COMMAND_INIT_DESCRIPTION), command.description(l));
        }
    }
}
