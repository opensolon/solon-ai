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

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 技能指令里提到的工具必须是本档实际提供的工具（各档按规模裁剪工具，指令文案不能提已裁掉的）
 */
class SkillTalentInstructionToolTest {
    private static final Pattern SKILL_TOOL = Pattern.compile("skill(read|list|search|refresh)");

    @Test
    void instructionMentionsOnlyOfferedTools() {
        SkillTalent[] talents = {
                new SkillTalent(new CliI18nFixtures.FakeSkills(2)),
                new SkillTalent(new CliI18nFixtures.FakeSkills(2)).summaryThreshold(1).listThreshold(10),
                new SkillTalent(new CliI18nFixtures.FakeSkills(3)).summaryThreshold(1).listThreshold(2)
        };

        for (String tag : new String[]{"en", "zh"}) {
            for (SkillTalent talent : talents) {
                Prompt prompt = CliI18nRender.prompt(tag);
                String instruction = talent.getInstruction(prompt);
                Set<String> offered = talent.getTools(prompt).stream().map(FunctionTool::name).collect(Collectors.toSet());

                Matcher m = SKILL_TOOL.matcher(instruction);
                while (m.find()) {
                    assertTrue(offered.contains(m.group()), tag + " 指令提到未提供的工具 " + m.group() + "，已提供 " + offered + "：\n" + instruction);
                }
            }
        }
    }
}
