/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.talents.cli;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.tool.FunctionTool;

import java.util.Collections;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型侧协议对齐 opencode：不论技能多少，都只有一个 {@code skill} 工具、一种清单形态
 */
class SkillTalentInstructionToolTest {
    /** 4.3.0 之前的技能工具名，指令里不能再出现 */
    private static final Pattern LEGACY_TOOL = Pattern.compile("skill(read|list|search|refresh)");

    @Test
    void singleToolAndSingleListFormRegardlessOfSize() {
        for (int count : new int[]{1, 2, 40, 150}) {
            SkillTalent talent = new SkillTalent(new CliI18nFixtures.FakeSkills(count));

            for (String tag : new String[]{"en", "zh"}) {
                Prompt prompt = CliI18nRender.prompt(tag);
                String instruction = talent.getInstruction(prompt);
                Set<String> offered = talent.getTools(prompt).stream().map(FunctionTool::name).collect(Collectors.toSet());

                assertEquals(Collections.singleton(SkillTalent.TOOL_SKILL), offered, count + " 个技能");
                assertFalse(LEGACY_TOOL.matcher(instruction).find(), tag + " 指令提到旧工具：\n" + instruction);
                assertTrue(instruction.contains("`skill`"), instruction);
                assertTrue(instruction.contains("<available_skills>"), count + " 个技能也要列清单");
                assertTrue(instruction.contains("<description>技能 " + count + "</description>"), "清单带描述");
            }
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void legacyThresholdsNoLongerChangeTheForm() {
        SkillTalent talent = new SkillTalent(new CliI18nFixtures.FakeSkills(3)).summaryThreshold(1).listThreshold(2);
        Prompt prompt = CliI18nRender.prompt("zh");

        assertTrue(talent.getInstruction(prompt).contains("<description>技能 3</description>"));
        assertEquals(1, talent.getTools(prompt).size());
    }
}
