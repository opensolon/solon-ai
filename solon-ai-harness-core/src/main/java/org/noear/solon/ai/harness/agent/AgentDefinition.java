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

import lombok.Getter;
import lombok.Setter;
import org.noear.snack4.ONode;
import org.noear.solon.ai.harness.permission.PermissionBehavior;
import org.noear.solon.ai.harness.permission.PermissionRule;
import org.noear.solon.ai.util.Markdown;
import org.noear.solon.ai.util.MarkdownUtil;
import org.noear.solon.core.util.Assert;
import org.noear.solon.lang.Preview;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.Consumer;

/**
 * 代理定义
 *
 * @author bai
 * @author noear
 * @since 3.9.5
 */
public class AgentDefinition {
    private static final Logger LOG = LoggerFactory.getLogger(AgentDefinition.class);

    public static final String AGENT_MAIN = "main";
    public static final String AGENT_GENERAL = "general";

    protected Metadata metadata = new Metadata();
    protected String systemPrompt;

    /**
     * 所属挂载别名（用于按挂载批量移除），null 表示内置代理
     */
    private String mountAlias;

    public AgentDefinition() {
        //用于反序列化
    }

    /**
     * 复制
     */
    public AgentDefinition copy() {
        AgentDefinition definition = new AgentDefinition();

        // 暂存规则，避免 Snack4 无法处理 PermissionRule
        List<PermissionRule> savedRules = metadata.permissionRules;
        metadata.permissionRules = null;

        definition.metadata = ONode.ofBean(metadata).toBean(Metadata.class);

        metadata.permissionRules = savedRules;
        definition.metadata.permissionRules = savedRules != null ? new ArrayList<>(savedRules) : null;

        definition.systemPrompt = systemPrompt;

        return definition;
    }

    public Metadata getMetadata() {
        return metadata;
    }

    public boolean isHidden() {
        return metadata.isHidden();
    }

    public String getName() {
        return metadata.getName();
    }

    public String getDescription() {
        return metadata.getDescription();
    }

    public String getModel() {
        return metadata.getModel();
    }

    /**
     * 推理强度（归一后）：low / medium / high / max；未配、auto 或无法识别时为 null（用模型默认）。
     * <p>兼容常见代理定义里的 xhigh：本引擎没有这一档，就近降为 high。</p>
     *
     * @since 4.0.4
     */
    public String getEffort() {
        return normalizeEffort(metadata.getEffort());
    }

    /**
     * 推理强度归一：空、auto 与无法识别的值都为 null
     */
    public static String normalizeEffort(String effort) {
        if (effort == null) {
            return null;
        }
        String v = effort.trim().toLowerCase(Locale.ROOT);
        switch (v) {
            case "low":
            case "medium":
            case "high":
            case "max":
                return v;
            case "xhigh":
                return "high";
            default:
                return null;
        }
    }

    public void setMetadata(Metadata metadata) {
        if (metadata == null) {
            this.metadata = new Metadata();
        } else {
            this.metadata = metadata;
        }
    }

    public String getSystemPrompt() {
        return systemPrompt;
    }

    public void setSystemPrompt(String systemPrompt) {
        this.systemPrompt = systemPrompt;
    }

    public String getMountAlias() {
        return mountAlias;
    }

    public void setMountAlias(String mountAlias) {
        this.mountAlias = mountAlias;
    }

    /**
     * 从已解析的 Markdown 文档构建运行时定义。
     */
    public static AgentDefinition fromParsedMarkdown(Markdown markdown) {
        AgentDefinition definition = new AgentDefinition();
        if (markdown == null) {
            return definition;
        }

        markdown.getMetadata().bindTo(definition.metadata);
        definition.systemPrompt = markdown.getContent();

        // Snack4 无法直接反序列化 PermissionRule，由运行时模型负责转换。
        ONode rulesNode = markdown.getMetadata().get("permissionRules");
        if (rulesNode != null && rulesNode.isArray()) {
            List<PermissionRule> rules = new ArrayList<>();
            for (ONode ruleNode : rulesNode.getArray()) {
                String toolName = ruleNode.get("toolName").getString();
                if (toolName == null) continue;

                String behaviorStr = ruleNode.get("behavior").getString();
                if (behaviorStr == null) continue;

                String pattern = ruleNode.get("pattern").getString();
                int priority = ruleNode.get("priority").getInt();
                PermissionBehavior behavior;
                try {
                    behavior = PermissionBehavior.valueOf(behaviorStr.trim().toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    // 写错一条只跳过这条，不让整个代理加载失败
                    LOG.warn("Agent '{}' permission rule skipped: unknown behavior '{}' (expected allow / deny / ask)",
                            definition.metadata.getName(), behaviorStr);
                    continue;
                }

                if (pattern != null && !pattern.isEmpty()) {
                    rules.add(PermissionRule.withPattern(toolName, behavior, pattern, priority));
                } else {
                    rules.add(PermissionRule.of(toolName, behavior, priority));
                }
            }
            definition.metadata.setPermissionRules(rules);
        }

        return definition;
    }

    public String toMarkdown() {
        return MarkdownUtil.toMarkdownWithMetadata(metadata.toFrontmatter(), systemPrompt);
    }


    //-------------------------


    /**
     * 代理元数据
     *
     * @author bai
     * @author noear
     * @since 3.9.5
     */
    @Setter
    @Getter
    public static class Metadata {
        private boolean enabled = true;
        private boolean hidden = false;
        private boolean primary = false;

        // 必需字段
        private String name;
        private String description;

        // 模型配置
        private String model;

        // 推理强度：low / medium / high / max（取值见 AgentDefinition#getEffort）。用到该智能体时作为它的缺省档位：
        // 直接对话时本轮显式选的档位优先；被委派时优先于发起方的档位（见 TaskTalent 的推理设置传递）。
        // 不配则：直接对话按本轮选择，被委派时与发起方同一模型才继承发起方的档位，否则用模型默认
        private String effort;

        // 最大推理回合数：正数生效，不配或 ≤ 0 时沿用引擎的值（缺省不限）。
        // 到上限后停用工具、让模型用文字收尾，子代理结果标 failure_kind=max_turns，可续跑
        private Integer maxTurns;

        // 允许工具
        private List<String> tools = new ArrayList<>();

        // 禁用工具
        private List<String> disallowedTools = new ArrayList<>();

        // 权限配置
        @Preview("4.0.4")
        private List<PermissionRule> permissionRules = new ArrayList<>();

        // ---- 声明的技能 / MCP（只记名字）：用到该智能体时转成本轮的选择 ----
        // 与 HarnessInput#selectedSkill / #selectedMcp 同一语义（收窄可见范围），与用户选择累加（见 AgentSelections#merge）。
        // 生效条件：tools 展开后含 skill / mcp 且未被禁用；失效的名字剔除，全部失效视为未声明（见 AgentSelections）。
        // skills 写技能标识（@mount/name，或短名）；mcpServers 写 MCP 服务的配置名（不支持内联定义）。

        private List<String> skills;
        private List<String> mcpServers;

        // ---- 以下为兼容常见代理定义格式的保留字段：只做解析与回写，引擎暂不据此改变行为 ----
        // （原样保留，避免读改写时丢失用户配置）

        private Object hooks;          // 暂不解析
        private String memory;         // user, project, local
        private Boolean background;
        private String isolation;      // worktree
        private String teamName;       // 所属团队名称（用于团队成员）

        /**
         * 元数据的 front matter 视图（供 {@link MarkdownUtil#toMarkdownWithMetadata} 写出，{@link #fromParsedMarkdown} 读回）
         *
         * <p>permissionRules 由 Snack4 无法序列化，转成 {@code {toolName, behavior, pattern?, priority?}}；
         * 自定义匹配器规则无法用 markdown 表达，不写（写成无模式会在读回后变成整个工具的规则）。</p>
         */
        protected Map<String, Object> toFrontmatter() {
            // 暂存 permissionRules，避免 Snack4 序列化不识别的类型
            List<PermissionRule> savedRules = this.permissionRules;
            this.permissionRules = null;

            Map<String, Object> map;
            try {
                map = new LinkedHashMap<>(ONode.ofBean(this).toBean(Map.class));
            } finally {
                this.permissionRules = savedRules;
            }
            map.remove("permissionRules");

            if (hasPermissionRules()) {
                List<Map<String, Object>> rules = new ArrayList<>();
                for (PermissionRule rule : permissionRules) {
                    if (rule.hasMatcher()) {
                        continue;
                    }
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("toolName", rule.toolName());
                    item.put("behavior", rule.behavior().name().toLowerCase(Locale.ROOT));
                    rule.pattern().ifPresent(p -> item.put("pattern", p));
                    if (rule.priority() != 0) {
                        item.put("priority", rule.priority());
                    }
                    rules.add(item);
                }
                if (rules.isEmpty() == false) {
                    map.put("permissionRules", rules);
                }
            }
            return map;
        }

        public void addPermissionRule(PermissionRule rule) {
            permissionRules.add(rule);
        }

        public void addPermissionRules(List<PermissionRule> rules) {
            if (rules != null) {
                permissionRules.addAll(rules);
            }
        }

        public void addTools(Collection<String> toolNames) {
            tools.addAll(toolNames);
        }

        public void addTools(String... toolNames) {
            tools.addAll(Arrays.asList(toolNames));
        }

        public void addTools(ToolName... toolNames) {
            for (ToolName p1 : toolNames) {
                tools.add(p1.getName());
            }
        }

        //------------

        public boolean hasModel() {
            return model != null && !model.isEmpty();
        }

        public boolean hasEffort() {
            return normalizeEffort(effort) != null;
        }

        public boolean hasPermissionRules() {
            return permissionRules != null && !permissionRules.isEmpty();
        }

        public boolean hasSkills() {
            return skills != null && !skills.isEmpty();
        }

        public boolean hasMcpServers() {
            return mcpServers != null && !mcpServers.isEmpty();
        }

        public boolean hasDisallowedTools() {
            return disallowedTools != null && !disallowedTools.isEmpty();
        }

        public boolean hasMemory() {
            return memory != null && !memory.isEmpty();
        }

        public boolean isBackground() {
            return background != null && background;
        }

        public boolean hasIsolation() {
            return isolation != null && !isolation.isEmpty();
        }

        public boolean hasTeamName() {
            return teamName != null && !teamName.isEmpty();
        }
    }

    /**
     * @since 4.0.4
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * @since 4.0.4
     */
    public static class Builder {
        private AgentDefinition definition = new AgentDefinition();

        public Builder systemPrompt(String systemPrompt) {
            definition.setSystemPrompt(systemPrompt);
            return this;
        }

        public Builder primary(boolean primary) {
            definition.getMetadata().setPrimary(primary);
            return this;
        }

        public Builder hidden(boolean hidden) {
            definition.getMetadata().setHidden(hidden);
            return this;
        }

        public Builder name(String name) {
            definition.getMetadata().setName(name);
            return this;
        }

        public Builder description(String description) {
            definition.getMetadata().setDescription(description);
            return this;
        }

        public Builder toolsAdd(Collection<String> toolNames) {
            definition.getMetadata().addTools(toolNames);
            return this;
        }

        public Builder toolsAdd(String... toolNames) {
            definition.getMetadata().addTools(toolNames);
            return this;
        }

        public Builder disallowedToolsAdd(Collection<String> toolNames) {
            definition.getMetadata().getDisallowedTools().addAll(toolNames);
            return this;
        }

        public Builder disallowedToolsAdd(String... toolNames) {
            definition.getMetadata().getDisallowedTools().addAll(Arrays.asList(toolNames));
            return this;
        }

        public Builder metadata(Consumer<Metadata> build) {
            build.accept(definition.getMetadata());
            return this;
        }

        public AgentDefinition build() {
            return definition;
        }
    }
}
