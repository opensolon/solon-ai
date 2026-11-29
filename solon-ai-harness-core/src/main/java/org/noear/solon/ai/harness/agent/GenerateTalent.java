/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.harness.agent;

import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.annotation.ToolMapping;
import org.noear.solon.ai.chat.talent.AbsTalent;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.i18n.HarnessI18n;
import org.noear.solon.ai.harness.i18n.HarnessI18nKeys;
import org.noear.solon.ai.i18n.AiI18n;
import org.noear.solon.annotation.Param;
import org.noear.solon.lang.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;

/**
 *
 * @author noear 2026/3/21 created
 *
 */
public class GenerateTalent extends AbsTalent {
    private static final Logger LOG = LoggerFactory.getLogger(GenerateTalent.class);

    private HarnessEngine engine;

    public GenerateTalent(HarnessEngine engine) {
        this.engine = engine;
    }


    /**
     * 创建子代理
     *
     * <p>失败返回 {@link ToolResult#error(String)}（文本带 {@code ERROR: } 前缀），成功返回
     * {@link ToolResult#success(String)}（文本带 {@code [OK] } 前缀）。</p>
     *
     * <p>只新建、不修改：名字已被占用时一律拒绝（全局与会话级都不覆盖），提示按模型能否直接调用给出下一步（见 {@link #conflictOf}）。</p>
     *
     * @param __locale 请求语言（由工具上下文注入；null 为默认语言）
     * @since 4.2
     */
    @ToolMapping(name = "generate",
            description = "动态构建一个具备特定专家知识和工具权限的子代理。用于将复杂大任务拆解给垂直领域的‘虚拟专家’执行。\n" +
                    "- 只有当系统指令中「当前可用的子代理」与「本会话专用的子代理」清单里都没有能胜任的代理时，才允许调用此工具；已有的直接用 task 调用。\n" +
                    "- 只能新建，不能修改或覆盖已有的子代理（同名一律拒绝）；本轮新建的子代理不会出现在清单里，以本工具的返回结果为准。\n" +
                    "- 创建前应查阅相关知识库和技能，以确保 systemPrompt 的专业性。")
    public ToolResult generate(
            @Param(name = "name", description = "子代理的唯一英文标识符（如 code_reviewer）") String name,
            @Param(name = "description", description = "对该代理职能的精炼描述，便于主代理后续识别和调用") String description,
            @Param(name = "systemPrompt", description = "核心指令集。需包含角色身份、技能范畴、输出格式规范及负面约束（避免废话）") String systemPrompt,
            @Param(name = "tools", required = false, description = "赋予子代理的工具权限（严禁全选，仅勾选任务相关项）。从给定列表中选择：\n" +
                    "- `read`，读取文件完整内容\n" +
                    "- `write`，写入文件完整内容\n" +
                    "- `edit`，修改文件内容（包括：read,write,edit）\n" +
                    "- `glob`，使用模式匹配\n" +
                    "- `grep`，基于正则表达式的全文检索\n" +
                    "- `list`，列出目录内容\n" +
                    "- `bash`，运行 Shell 命令\n" +
                    "- `skill`，调用预定义的技能模块\n" +
                    "- `mcp`，MCP 网关工具集\n" +
                    "- `code`，编码指导模块\n" +
                    "- `todo`，任务清单管理\n" +
                    "- `webfetch`，直接抓取特定网页内容\n" +
                    "- `websearch`，互联网通用搜索\n" +
                    "- `codesearch`，互联网代码仓库搜索\n" +
                    "- `*`，全量授权") List<String> tools,
            @Param(name = "skills", description = "该子代理要用的已安装技能标识（技能清单里的 name，如 @user-skills/xxx）。用到该子代理时只显示这些技能并预加载正文；不是能力标签，不要自造", required = false) List<String> skills,
            @Param(name = "saveToFile", description = "是否持久化。true：写入工作区代理目录，所有会话可用（通用、可复用的专家角色）；false：仅当前会话可用（临时任务助手）。", defaultValue = "false", required = false) Boolean saveToFile,
            String __cwd,
            String __sessionId,
            String __locale
    ) {
        final Locale locale = AiI18n.toLocale(__locale);

        if (name == null || !name.matches("^[a-zA-Z0-9_-]+$")) {
            return err(HarnessI18n.get(locale, HarnessI18nKeys.GENERATE_ERROR_BAD_NAME));
        }

        try {
            final AgentSession session = engine.getSessionOrNull(__sessionId);

            // 名字已被占用（含保留名、禁用名）一律不覆盖；按模型能否直接调用给出下一步
            String conflict = conflictOf(session, name, locale);
            if (conflict != null) {
                return err(conflict);
            }

            AgentDefinition definition = new AgentDefinition();

            definition.setSystemPrompt(systemPrompt);

            definition.getMetadata().setName(name);
            definition.getMetadata().setDescription(description);
            definition.getMetadata().setEnabled(true);

            definition.getMetadata().setTools(tools);
            definition.getMetadata().setSkills(skills);

            boolean shouldSave = saveToFile != null && saveToFile;

            if (shouldSave) {
                // 全局：受持久化策略约束（SERVER 缺省拒绝）
                if (engine.getAgentPersistPolicy().test(session, definition) == false) {
                    return err(HarnessI18n.get(locale, HarnessI18nKeys.GENERATE_ERROR_GLOBAL_DENIED));
                }
                // 经工作区来源写入 <harnessAgents>/<name>.md（与工作区 agents 挂载同口径，不再硬编码 .soloncode、不随 cwd 漂移）
                String agentPath = engine.getHarnessAgents() + name + ".md";
                if (engine.getWorkspaceSource().exists(agentPath)) {
                    return err(HarnessI18n.fmt(locale, HarnessI18nKeys.GENERATE_ERROR_FILE_EXISTS, "path", agentPath));
                }
                if (engine.getAgentManager().addAgentIfAbsent(definition) == false) {
                    // 并发下同名先一步登记
                    return err(conflictOrTaken(session, name, locale));
                }
                engine.getWorkspaceSource().writeString(agentPath, definition.toMarkdown());
                if (LOG.isDebugEnabled()) {
                    LOG.debug("Agent 定义已保存到: {}", agentPath);
                }
            } else {
                // 会话级：只对本会话可见（随会话快照保存，不进引擎级注册表）
                if (session == null) {
                    return err(HarnessI18n.get(locale, HarnessI18nKeys.GENERATE_ERROR_NO_SESSION));
                }
                if (SessionAgents.putIfAbsent(session, definition, SessionAgents.MAX_PER_SESSION) == false) {
                    // 并发下同名先一步登记，否则就是已达上限
                    String raced = conflictOf(session, name, locale);
                    return err(raced != null ? raced : HarnessI18n.fmt(locale, HarnessI18nKeys.GENERATE_ERROR_SESSION_FULL,
                            "max", SessionAgents.MAX_PER_SESSION));
                }
                session.updateSnapshot();
            }

            String scope = shouldSave
                    ? HarnessI18n.get(locale, HarnessI18nKeys.GENERATE_SCOPE_GLOBAL)
                    : HarnessI18n.get(locale, HarnessI18nKeys.GENERATE_SCOPE_SESSION);
            return ToolResult.success("[OK] " + HarnessI18n.fmt(locale, HarnessI18nKeys.GENERATE_OK,
                    "scope", scope, "name", name, "description", description));

        } catch (Throwable e) {
            LOG.error("创建子代理失败: name={}, error={}", name, e.getMessage(), e);
            return err(HarnessI18n.fmt(locale, HarnessI18nKeys.GENERATE_ERROR_FAILED, "error", e.getMessage()));
        }
    }

    /** 现有职能在提示里的最大长度（只为帮模型判断复用还是换名，不必完整） */
    private static final int MAX_DESCRIPTION_CHARS = 200;

    /**
     * 名字的占用提示（与系统指令里的子代理清单、task 的解析同口径）；未被占用返回 null。
     *
     * <ul>
     *   <li>清单里有（模型可直接调用）：已存在，附现有职能，引导直接调用或换名；</li>
     *   <li>保留名（main / general / 内置代理）且不在清单里：保留名；</li>
     *   <li>其它占用（隐藏、停用、被禁用的定义，或不可用的会话级定义）：只说已被占用、请换名，不透露定义内容。</li>
     * </ul>
     */
    private @Nullable String conflictOf(@Nullable AgentSession session, String name, Locale locale) {
        AgentDefinition listed = listedAgentOf(session, name);
        if (listed != null) {
            return HarnessI18n.fmt(locale, HarnessI18nKeys.GENERATE_ERROR_EXISTS,
                    "name", name, "description", brief(engine.getAgentDescription(listed, locale)));
        }

        if (engine.isReservedAgentName(name)) {
            return HarnessI18n.fmt(locale, HarnessI18nKeys.GENERATE_ERROR_RESERVED, "name", name);
        }

        AgentManager manager = engine.getAgentManager();
        if (manager.getDisallowedAgents().contains(name) || manager.hasAgent(name)
                || SessionAgents.get(session, name) != null) {
            return HarnessI18n.fmt(locale, HarnessI18nKeys.GENERATE_ERROR_NAME_TAKEN, "name", name);
        }

        return null;
    }

    /** 已确认被占用时的提示（{@link #conflictOf} 判不出来时按「已被占用」兜底） */
    private String conflictOrTaken(@Nullable AgentSession session, String name, Locale locale) {
        String conflict = conflictOf(session, name, locale);
        return conflict != null ? conflict
                : HarnessI18n.fmt(locale, HarnessI18nKeys.GENERATE_ERROR_NAME_TAKEN, "name", name);
    }

    /**
     * 系统指令清单里列出的同名子代理：本会话的会话级子代理优先（同 {@link HarnessEngine#resolveAgent}），
     * 其次引擎级的可见代理（{@link AgentManager#getAgents()}，不含隐藏与不可用的）。不在清单里返回 null。
     */
    private @Nullable AgentDefinition listedAgentOf(@Nullable AgentSession session, String name) {
        AgentDefinition local = SessionAgents.get(session, name);
        if (local != null) {
            // 会话级同名遮蔽引擎级：它不可用时，这个名字在本会话里就调不到
            return engine.getAgentManager().isAvailable(local) ? local : null;
        }

        for (AgentDefinition agent : engine.getAgentManager().getAgents()) {
            if (name.equals(agent.getName())) {
                return agent;
            }
        }
        return null;
    }

    /** 职能摘要：压成一行并限长；没有描述时为 "-" */
    private static String brief(@Nullable String description) {
        if (description == null || description.trim().isEmpty()) {
            return "-";
        }
        String text = description.trim().replaceAll("\\s+", " ");
        if (text.length() <= MAX_DESCRIPTION_CHARS) {
            return text;
        }
        int cut = MAX_DESCRIPTION_CHARS;
        if (Character.isHighSurrogate(text.charAt(cut - 1))) {
            cut--;
        }
        return text.substring(0, cut) + "...";
    }

    /**
     * 失败结果：文本带 {@code ERROR: } 前缀给模型看（模型只能从文本判断成败），
     * 失败标记给宿主看（前端、统计、goal 证据不必解析文案）。两者在此一处生成，避免一处有、一处漏。
     */
    private static ToolResult err(String body) {
        return ToolResult.error("ERROR: " + body);
    }
}