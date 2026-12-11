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
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.mount.catalog.SkillCatalog;
import org.noear.solon.ai.mount.catalog.SkillContent;
import org.noear.solon.ai.mount.catalog.SkillDescriptor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 视野与可用名单在 {@code skill} 工具执行层的传导：视野不约束加载，可用名单是强制边界；隐式参数不暴露给模型。
 */
class SkillTalentScopeToolTest {
    private static SkillTalent talent() {
        return new SkillTalent(new ScopeFakeCatalog());
    }

    private static FunctionTool skillTool(SkillTalent talent) {
        Map<String, FunctionTool> tools = new HashMap<>();
        for (FunctionTool t : talent.getToolAry()) {
            tools.put(t.name(), t);
        }
        assertEquals(1, tools.size(), "只有一个技能工具");
        return tools.get(SkillTalent.TOOL_SKILL);
    }

    private static String content(Object result) {
        return result instanceof ToolResult ? ((ToolResult) result).getContent() : String.valueOf(result);
    }

    @Test
    void implicitParamsAreInvisibleInSchema() {
        for (FunctionTool t : talent().getToolAry()) {
            // 隐式参数不能出现在 schema 里，否则模型会看到并试图填写它
            assertFalse(t.inputSchema().contains("_skills_selected"), t.name() + " schema leaks implicit param");
            assertFalse(t.inputSchema().contains("_skills_allowed"), t.name() + " schema leaks implicit param");
            assertTrue(t.inputSchema().contains("\"name\""), t.inputSchema());
        }
    }

    @Test
    void skillStillLoadsSkillOutsideSelection() throws Throwable {
        // 视野不是权限：点名加载必须放行（引用链不断）
        Map<String, Object> callArgs = new HashMap<>();
        callArgs.put(SkillTalent.CTX_SKILLS_SELECTED, Arrays.asList("@m/a"));
        callArgs.put("name", "@m/b");

        assertTrue(content(skillTool(talent()).handle(callArgs)).contains("B 的正文"));
    }

    @Test
    void skillOutsideAllowedLooksLikeMissing() throws Throwable {
        FunctionTool skill = skillTool(talent());

        Map<String, Object> callArgs = new HashMap<>();
        callArgs.put(SkillTalent.CTX_SKILLS_ALLOWED, Arrays.asList("@m/a"));
        callArgs.put("name", "@m/b");
        String denied = content(skill.handle(callArgs));
        assertFalse(denied.contains("B 的正文"));

        callArgs.put("name", "@m/none");
        String missing = content(skill.handle(callArgs));
        assertTrue(denied.replace("@m/b", "X").equals(missing.replace("@m/none", "X")),
                "越界与不存在同口径，不泄露存在性");

        callArgs.put("name", "@m/a");
        assertTrue(content(skill.handle(callArgs)).contains("A 的正文"), "边界内放行");
    }

    @Test
    void allowedBoundsTheListEvenWithoutSelection() {
        Prompt prompt = Prompt.of("hi");
        prompt.attrPut(SkillTalent.CTX_SKILLS_ALLOWED, Arrays.asList("@m/b"));
        String instruction = talent().getInstruction(prompt);
        assertTrue(instruction.contains("<id>@m/b</id>"));
        assertFalse(instruction.contains("<id>@m/a</id>"));

        Prompt none = Prompt.of("hi");
        none.attrPut(SkillTalent.CTX_SKILLS_ALLOWED, Arrays.asList());
        assertNull(talent().getInstruction(none), "空边界 = 全部禁止");
        assertNull(talent().getTools(none));
    }

    // ---------- 测试替身 ----------

    private static class ScopeFakeCatalog implements SkillCatalog {
        private final Map<String, SkillDescriptor> skills = new LinkedHashMap<>();
        private final Map<String, SkillContent> contents = new LinkedHashMap<>();

        ScopeFakeCatalog() {
            add(new SkillDescriptor("@m/a", "a", "技能 A", "1.0"), "A 的正文");
            add(new SkillDescriptor("@m/b", "b", "技能 B", "1.0"), "B 的正文");
        }

        private void add(SkillDescriptor descriptor, String text) {
            skills.put(descriptor.getId(), descriptor);
            contents.put(descriptor.getId(),
                    new SkillContent(descriptor, text, "\n<skill_content name=\"" + descriptor.getName()
                            + "\">\n" + text + "\n</skill_content>\n"));
        }

        @Override
        public void refresh() {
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
            return contents.get("@" + name);
        }

        @Override
        public boolean isAllowed(SkillDescriptor descriptor) {
            return descriptor != null && skills.containsKey(descriptor.getId());
        }
    }
}
