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
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.mount.catalog.SkillCatalog;
import org.noear.solon.ai.mount.catalog.SkillContent;
import org.noear.solon.ai.mount.catalog.SkillDescriptor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 技能清单（视野收窄、空语义、转义、禁止模型调用）、预加载与加载未命中的重扫。
 */
class SkillTalentSelectionTest {
    private static SkillTalent talent(int preloadLimit) {
        SkillTalent talent = new SkillTalent(new FakeCatalog());
        return talent.preloadCharLimit(preloadLimit);
    }

    private static Prompt selecting(String... names) {
        Prompt prompt = Prompt.of("hi");
        prompt.attrPut(SkillTalent.CTX_SKILLS_SELECTED, Arrays.asList(names));
        return prompt;
    }

    @Test
    void withoutSelectionShowsAllSkills() {
        String instruction = talent(0).getInstruction(Prompt.of("hi"));

        assertNotNull(instruction);
        assertTrue(instruction.contains("<id>@m/a</id>"));
        assertTrue(instruction.contains("<id>@m/b</id>"));
        assertTrue(instruction.contains("<description>技能 A</description>"));
    }

    @Test
    void selectionNarrowsListByFullId() {
        String instruction = talent(0).getInstruction(selecting("@m/a"));

        assertTrue(instruction.contains("<id>@m/a</id>"));
        assertFalse(instruction.contains("<id>@m/b</id>"));
    }

    @Test
    void selectionMatchesShortName() {
        String instruction = talent(0).getInstruction(selecting("b"));

        assertTrue(instruction.contains("<id>@m/b</id>"));
        assertFalse(instruction.contains("<id>@m/a</id>"));
    }

    @Test
    void selectionMatchesIdWrittenWithoutPrefix() {
        String instruction = talent(0).getInstruction(selecting("m/a"));

        assertTrue(instruction.contains("<id>@m/a</id>"));
        assertFalse(instruction.contains("<id>@m/b</id>"));
    }

    @Test
    void unknownSelectionYieldsNoTalentAtAllInsteadOfFallingBackToAll() {
        SkillTalent talent = talent(0);
        Prompt prompt = selecting("@m/missing");

        // 空视图不得回退全量：否则"只勾了一个不存在的技能"会静默变成"全部可用"
        assertNull(talent.getInstruction(prompt));
        assertNull(talent.getTools(prompt));
    }

    @Test
    void listIsSortedByIdAndEscaped() {
        FakeCatalog catalog = new FakeCatalog();
        catalog.add(new SkillDescriptor("@m/0", "0", "用 <b> & \"引号\"", "1.0"), "零");
        String instruction = new SkillTalent(catalog).getInstruction(Prompt.of("hi"));

        assertTrue(instruction.contains("<description>用 &lt;b&gt; &amp; \"引号\"</description>"), "元素文本不转义引号：" + instruction);
        assertTrue(instruction.indexOf("<id>@m/0</id>") < instruction.indexOf("<id>@m/a</id>"), "按标识排序");
    }

    // ---------- 预加载（缺省关闭） ----------

    @Test
    void preloadIsOffByDefault() {
        String instruction = new SkillTalent(new FakeCatalog()).getInstruction(selecting("@m/a"));

        assertFalse(instruction.contains("A 的正文"), "缺省只收窄清单，不预加载正文");
        assertTrue(instruction.contains("<id>@m/a</id>"));
    }

    @Test
    void selectedSkillIsPreloadedWhenEnabled() {
        String instruction = talent(12000).getInstruction(selecting("@m/a"));

        assertTrue(instruction.contains("<skill_content name=\"a\">"));
        assertTrue(instruction.contains("A 的正文"));
        assertTrue(instruction.contains("用户选定的技能（已加载）"));
    }

    @Test
    void preloadSkipsSkillsOverBudget() {
        String instruction = talent(1).getInstruction(selecting("@m/a"));

        assertFalse(instruction.contains("A 的正文"));
        assertFalse(instruction.contains("用户选定的技能"), "没有可预加载的就不出标题");
        assertTrue(instruction.contains("<id>@m/a</id>"), "超预算的技能仍在清单里");
    }

    // ---------- 禁止模型调用（disable-model-invocation） ----------

    @Test
    void notModelInvocableSkillIsHiddenButLoadableByName() {
        FakeCatalog catalog = new FakeCatalog();
        catalog.add(new SkillDescriptor("@m/h", "h", "技能 H", "1.0", false), "H 的正文");
        SkillTalent talent = new SkillTalent(catalog);

        assertFalse(talent.getInstruction(Prompt.of("hi")).contains("@m/h"), "不进清单");
        // 同 opencode 的 autoinvoke=false：只是不进清单，用户点名时照常加载
        ToolResult result = talent.skill("h", null, null);
        assertFalse(result.isError(), result.getContent());
        assertTrue(result.getContent().contains("H 的正文"));
        // 可用名单仍然生效
        assertTrue(talent.skill("h", Arrays.asList("@m/a"), null).isError());
    }

    @Test
    void onlyHiddenSkillsSelectedStillOffersToolAndInstructionMatchesTools() {
        FakeCatalog catalog = new FakeCatalog();
        catalog.add(new SkillDescriptor("@m/h", "h", "技能 H", "1.0", false), "H 的正文");

        // 不预加载：没有清单也没有正文，指令不出现，但工具要在（用户写 $h 时模型能加载）
        SkillTalent plain = new SkillTalent(catalog);
        assertNull(plain.getInstruction(selecting("@m/h")));
        assertNotNull(plain.getTools(selecting("@m/h")));
        assertFalse(plain.skill("h", null, null).isError());

        // 预加载：指令提到 skill 工具，工具也必须在
        SkillTalent preload = new SkillTalent(catalog).preloadCharLimit(12000);
        String instruction = preload.getInstruction(selecting("@m/h"));
        assertTrue(instruction.contains("H 的正文"));
        assertTrue(instruction.contains("`skill`"));
        assertNotNull(preload.getTools(selecting("@m/h")), "指令提到的工具必须提供");
        assertTrue(preload.getTools(selecting("@m/h")).stream().anyMatch(t -> SkillTalent.TOOL_SKILL.equals(t.name())));
    }

    // ---------- 选定提示 ----------

    @Test
    void selectionAddsLoadFirstHintOnlyWhenSelected() {
        assertTrue(talent(0).getInstruction(selecting("@m/a")).contains("下列技能是为本次对话选定的"));
        assertFalse(talent(0).getInstruction(Prompt.of("hi")).contains("下列技能是为本次对话选定的"));
    }

    // ---------- 清单规模 ----------

    @Test
    void longDescriptionIsNormalizedAndTruncated() {
        FakeCatalog catalog = new FakeCatalog();
        StringBuilder longDesc = new StringBuilder("第一行\n\n  第二行  ");
        for (int i = 0; i < 100; i++) {
            longDesc.append("很长的描述");
        }
        catalog.add(new SkillDescriptor("@m/0", "0", longDesc.toString(), "1.0"), "零");
        String instruction = new SkillTalent(catalog).listCharBudget(0).getInstruction(Prompt.of("hi"));

        assertTrue(instruction.contains("<description>第一行 第二行 很长的描述很长的描述"), instruction);
        assertTrue(instruction.contains("…</description>"), "超长截断");
        assertTrue(instruction.contains("<description>技能 A</description>"), "短描述不变");
    }

    @Test
    void overBudgetShortensEveryDescriptionToFirstSentence() {
        FakeCatalog catalog = new FakeCatalog();
        catalog.add(new SkillDescriptor("@m/0", "0", "生成图表。支持折线、柱状、饼图等多种类型。", "1.0"), "零");
        catalog.add(new SkillDescriptor("@m/1", "1", "Send mail. Supports reply and forward.", "1.0"), "一");

        String within = new SkillTalent(catalog).getInstruction(Prompt.of("hi"));
        assertTrue(within.contains("支持折线"), "预算内保留完整描述");

        String over = new SkillTalent(catalog).listCharBudget(10).getInstruction(Prompt.of("hi"));
        assertTrue(over.contains("<description>生成图表。</description>"), over);
        assertTrue(over.contains("<description>Send mail.</description>"), over);
        assertTrue(over.contains("<id>@m/a</id>"), "结构不变，技能一个不少");
    }

    // ---------- 加载未命中：节流重扫 ----------

    @Test
    void missRefreshesCatalogOnceAndFindsNewSkill() {
        FakeCatalog catalog = new FakeCatalog();
        catalog.onRefresh = () -> catalog.add(new SkillDescriptor("@m/new", "new", "新技能", "1.0"), "新的正文");
        SkillTalent talent = new SkillTalent(catalog);

        ToolResult result = talent.skill("new", null, null);
        assertFalse(result.isError(), result.getContent());
        assertTrue(result.getContent().contains("新的正文"));
        assertEquals(1, catalog.refreshCount);
    }

    @Test
    void missRefreshIsThrottledPerName() {
        FakeCatalog catalog = new FakeCatalog();
        SkillTalent talent = new SkillTalent(catalog);
        long[] now = {1_000_000L};
        talent.clock = () -> now[0];

        assertTrue(talent.skill("nope", null, null).isError());
        assertTrue(talent.skill("nope", null, null).isError());
        assertEquals(1, catalog.refreshCount, "同一个名字 30 秒内不再重扫");

        now[0] += 1;
        talent.skill("other", null, null);
        assertEquals(2, catalog.refreshCount, "另一个名字不受前一个名字的限制");

        now[0] += SkillTalent.MISS_REFRESH_INTERVAL_MS;
        talent.skill("nope", null, null);
        assertEquals(3, catalog.refreshCount);
    }

    // ---------- 自动发现开关 ----------

    @Test
    void discoveryEnabledIsOnByDefault() {
        SkillTalent talent = talent(0);

        assertTrue(talent.isDiscoveryEnabled());
        assertNotNull(talent.getTools(Prompt.of("hi")));
    }

    @Test
    void discoveryEnabledOffWithoutSelectionProvidesNoSkills() {
        SkillTalent talent = talent(0).discoveryEnabled(false);
        Prompt prompt = Prompt.of("hi");

        // 清单与技能工具一起消失
        assertNull(talent.getInstruction(prompt));
        assertNull(talent.getTools(prompt));
    }

    @Test
    void discoveryEnabledOffKeepsSelectionBehavior() {
        SkillTalent talent = talent(12000).discoveryEnabled(false);
        Prompt prompt = selecting("@m/a");

        String instruction = talent.getInstruction(prompt);
        assertNotNull(instruction);
        assertTrue(instruction.contains("A 的正文"));
        assertTrue(instruction.contains("<id>@m/a</id>"));
        assertFalse(instruction.contains("<id>@m/b</id>"));
        assertNotNull(talent.getTools(prompt));
    }

    @Test
    void discoveryEnabledCanBeSwitchedBackOn() {
        SkillTalent talent = talent(0).discoveryEnabled(false).discoveryEnabled(true);

        String instruction = talent.getInstruction(Prompt.of("hi"));
        assertNotNull(instruction);
        assertTrue(instruction.contains("<id>@m/a</id>"));
        assertTrue(instruction.contains("<id>@m/b</id>"));
    }

    // ---------- 测试替身 ----------

    private static class FakeCatalog implements SkillCatalog {
        private final Map<String, SkillDescriptor> skills = new LinkedHashMap<>();
        private final Map<String, SkillContent> contents = new LinkedHashMap<>();
        Runnable onRefresh;
        int refreshCount;

        FakeCatalog() {
            add(new SkillDescriptor("@m/a", "a", "技能 A", "1.0"), "A 的正文");
            add(new SkillDescriptor("@m/b", "b", "技能 B", "1.0"), "B 的正文");
        }

        void add(SkillDescriptor descriptor, String text) {
            skills.put(descriptor.getId(), descriptor);
            contents.put(descriptor.getId(),
                    new SkillContent(descriptor, text, "<skill_content name=\"" + descriptor.getName()
                            + "\">\n" + text + "\n</skill_content>"));
        }

        @Override
        public void refresh() {
            refreshCount++;
            if (onRefresh != null) {
                onRefresh.run();
            }
        }

        @Override
        public int getSkillCount() {
            return skills.size();
        }

        @Override
        public Collection<SkillDescriptor> getDescriptors() {
            return new ArrayList<>(skills.values());
        }

        @Override
        public SkillDescriptor getDescriptor(String name) {
            return skills.get(name);
        }

        @Override
        public SkillContent readContent(String name) {
            SkillContent direct = contents.get(name);
            if (direct != null) {
                return direct;
            }
            direct = contents.get("@" + name);
            if (direct != null) {
                return direct;
            }
            for (SkillContent c : contents.values()) {
                if (c.getDescriptor().getName().equals(name)) {
                    return c;
                }
            }
            return null;
        }

        @Override
        public boolean isAllowed(SkillDescriptor descriptor) {
            return descriptor != null && skills.containsKey(descriptor.getId());
        }
    }
}
