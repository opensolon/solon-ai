/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.talents.cli;

import org.noear.solon.ai.annotation.ToolMapping;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.talent.AbsTalent;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.i18n.AiI18n;
import org.noear.solon.ai.mount.catalog.SkillCatalog;
import org.noear.solon.ai.mount.catalog.SkillContent;
import org.noear.solon.ai.mount.catalog.SkillDescriptor;
import org.noear.solon.ai.talents.cli.i18n.CliI18n;
import org.noear.solon.ai.talents.cli.i18n.CliI18nKeys;
import org.noear.solon.annotation.Param;
import org.noear.solon.lang.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 技能管理器（模型侧协议对齐 opencode）
 *
 * <ul>
 *   <li>只提供一个工具 {@code skill(name)}：加载技能正文（{@code <skill_content>}，见 {@code DefaultSkillCatalog}）；
 *       技能目录下的其它文件用文件工具按逻辑路径读取。</li>
 *   <li>技能清单只有一种形态：指令里的 {@code <available_skills>}（标识 + 名称 + 描述），不分档、不搜索。</li>
 *   <li>{@code disable-model-invocation: true} 的技能不进清单（模型不会自己想到用它），但用户点名时 {@code skill} 照常加载（同 opencode 的 {@code autoinvoke=false}）。</li>
 * </ul>
 *
 * <p>宿主侧控制不进入模型协议：视野（{@link #CTX_SKILLS_SELECTED}，只收窄清单）、可用名单（{@link #CTX_SKILLS_ALLOWED}，
 * 强制边界）、自动发现开关（{@link #discoveryEnabled(boolean)}）、选定技能预加载（{@link #preloadCharLimit(int)}，缺省关闭）。</p>
 */
public class SkillTalent extends AbsTalent {
    private static final Logger LOG = LoggerFactory.getLogger(SkillTalent.class);

    /**
     * 技能工具名
     *
     * @since 4.3.0
     */
    public static final String TOOL_SKILL = "skill";

    /**
     * 4.3.0 之前的技能工具名（已合并为 {@link #TOOL_SKILL}）：代理定义、作用域与权限规则里写了旧名时按 {@code skill} 处理
     *
     * @since 4.3.0
     */
    public static final List<String> LEGACY_TOOLS = Collections.unmodifiableList(
            Arrays.asList("skillread", "skilllist", "skillsearch", "skillrefresh"));

    /**
     * 工具名归一：旧的技能工具名归为 {@link #TOOL_SKILL}，其它原样返回
     *
     * @since 4.3.0
     */
    public static String canonicalToolName(String toolName) {
        return toolName != null && LEGACY_TOOLS.contains(toolName.toLowerCase(Locale.ROOT)) ? TOOL_SKILL : toolName;
    }

    public final static String CTX_SKILLS_SELECTED = "_skills_selected";
    public static List<String> getSelected(Prompt prompt) {
        if (prompt == null) {
            return Collections.emptyList();
        }

        return getSelected(prompt.attrs());
    }

    public static List<String> getSelected(Map<String,Object> toolContext) {
        return toSelected(toolContext, CTX_SKILLS_SELECTED);
    }

    /**
     * 弱类型读取视野：toolContext 本质是 {@code Map<String,Object>}，
     * 宿主可能写 Collection / 数组 / 逗号分隔字符串。强转会在类型不符时
     * 抛 ClassCastException 打死整轮对话，所以统一归一化。
     */
    public static List<String> toSelected(Map<String,Object> map, String key) {
        if (map == null) {
            return Collections.emptyList();
        }

        Object tmp = map.get(key);
        if (tmp == null) {
            return Collections.emptyList();
        }

        List<String> result = new ArrayList<>();
        if (tmp instanceof Collection) {
            for (Object item : (Collection<?>) tmp) {
                if (item != null && item.toString().trim().length() > 0) {
                    result.add(item.toString().trim());
                }
            }
        } else if (tmp instanceof String[]) {
            for (String item : (String[]) tmp) {
                if (item != null && item.trim().length() > 0) {
                    result.add(item.trim());
                }
            }
        } else {
            // 单值（含逗号分隔）兑底
            for (String item : tmp.toString().split(",")) {
                if (item.trim().length() > 0) {
                    result.add(item.trim());
                }
            }
        }

        return result;
    }

    public static void putSelected(Prompt prompt, List<String> skillNames){
         prompt.attrPut(CTX_SKILLS_SELECTED, skillNames);
    }

    /**
     * 技能工具的可用名单（值为 {@code List<String>}，与「视野」不同）：键存在时，
     * {@code skill} 工具及系统提示里的清单与预加载只认名单内的技能；
     * 空名单表示全部禁止，越界按「不存在」处理。由宿主的请求级作用域写入。
     *
     * <p>只约束技能工具：技能挂载点仍可经文件工具或 bash 访问。需要文件级隔离时，
     * 不要把名单外的技能挂进该引擎。</p>
     *
     * @since 4.2.0
     */
    public final static String CTX_SKILLS_ALLOWED = "_skills_allowed";

    /**
     * 读取可用名单（未设置返回 null = 不限制）
     *
     * @since 4.2.0
     */
    @Nullable
    @SuppressWarnings("unchecked")
    public static List<String> getAllowed(@Nullable Map<String, Object> map) {
        return map == null ? null : (List<String>) map.get(CTX_SKILLS_ALLOWED);
    }


    /**
     * 未命中重扫目录的最短间隔（毫秒，按名字计）：模型反复写错名字时不反复全量扫描（远程挂载还要走网络）
     */
    static final long MISS_REFRESH_INTERVAL_MS = 30_000L;
    /** 清单里单条描述的上限（字符，与 deepseek-harness 一致）：先把连续空白压成空格再截断 */
    static final int DESCRIPTION_MAX_CHARS = 500;
    /**
     * 缺省的清单预算（字符，与 ZCode 一致）。按本机真实技能描述实测（cl100k）：约 50 个技能时达到预算（约 7.5k token）；
     * 超出后压成首句，每个技能约 190 字符 / 62 token（100 个约 6k token、300 个约 19k token）
     */
    public static final int DEFAULT_LIST_CHAR_BUDGET = 20_000;
    /** 清单超预算时每条描述压到的长度（字符） */
    static final int SHORT_DESCRIPTION_CHARS = 100;

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern SENTENCE_END = Pattern.compile("[。！？；]|[.!?;](?=\\s|$)");

    private volatile SkillCatalog skillCatalog;

    /**
     * 选定技能的预加载字符预算（缺省 0 = 不预加载）
     * <p>
     * 大于 0 时，把选定技能的正文（{@code <skill_content>}）放进本轮指令，超预算的技能跳过（仍在清单里，模型可自行加载）。
     * 预加载每一轮都会占上下文，所以缺省关闭：选定只收窄清单，并提示模型动手前先加载。
     */
    private int preloadCharLimit = 0;
    /** 清单预算（字符，&lt;=0 不限）：超出时每条描述压成首句 */
    private int listCharBudget = DEFAULT_LIST_CHAR_BUDGET;
    /**
     * 自动发现（默认开启）：未指定技能选择时，是否把全部可用技能提供给模型
     */
    private volatile boolean discoveryEnabled = true;
    /** 按名字记录的上次未命中重扫时间（超过 256 个名字时清空重记） */
    private final Map<String, Long> missRefreshByName = new ConcurrentHashMap<>();
    /** 时钟（测试可替换） */
    LongSupplier clock = System::currentTimeMillis;
    /** 已作废的分档参数只提示一次 */
    private final AtomicBoolean thresholdWarned = new AtomicBoolean();

    public SkillTalent(SkillCatalog skillCatalog) {
        this.skillCatalog = Objects.requireNonNull(skillCatalog, "skillCatalog");
    }

    public SkillCatalog getSkillCatalog() {
        return skillCatalog;
    }

    public void setSkillCatalog(SkillCatalog skillCatalog) {
        this.skillCatalog = Objects.requireNonNull(skillCatalog, "skillCatalog");
    }

    /**
     * @deprecated 4.3.0 技能清单不再按数量分档（只有一种形态，对齐 opencode），此方法不再起作用；
     * 控制清单大小用 {@link #listCharBudget(int)}
     */
    @Deprecated
    public SkillTalent summaryThreshold(int val) {
        warnThresholdIgnored("summaryThreshold");
        return this;
    }

    /**
     * @deprecated 4.3.0 技能清单不再按数量分档（只有一种形态，对齐 opencode），此方法不再起作用；
     * 控制清单大小用 {@link #listCharBudget(int)}
     */
    @Deprecated
    public SkillTalent listThreshold(int val) {
        warnThresholdIgnored("listThreshold");
        return this;
    }

    /**
     * @deprecated 4.2.0 改名为 listThreshold；4.3.0 起技能清单不再分档，此方法不再起作用
     */
    @Deprecated
    public SkillTalent searchThreshold(int val) {
        warnThresholdIgnored("searchThreshold");
        return this;
    }

    private void warnThresholdIgnored(String method) {
        if (thresholdWarned.compareAndSet(false, true)) {
            LOG.warn("SkillTalent.{} is ignored since 4.3.0: the skill list has a single form (no SUMMARY/LIST/SEARCH modes), "
                    + "use listCharBudget to limit its size", method);
        }
    }

    /**
     * 选定技能的预加载字符预算（缺省 0 = 不预加载，只收窄清单）
     */
    public SkillTalent preloadCharLimit(int val) {
        this.preloadCharLimit = Math.max(0, val);
        return this;
    }

    /**
     * 清单预算（字符，缺省 {@value #DEFAULT_LIST_CHAR_BUDGET}，&lt;=0 不限）：整份清单超出时，
     * 每条描述压成首句（最多 {@value #SHORT_DESCRIPTION_CHARS} 字），结构不变。单条描述另按 {@value #DESCRIPTION_MAX_CHARS} 字截断。
     *
     * <p>这是软预算：压缩后清单仍随技能数线性增长（每个约 62 token），不会截掉技能。技能上百时，
     * 宿主应收窄可见范围（可用名单、智能体声明的 {@code skills}、关闭自动发现），而不是指望预算兜底。</p>
     *
     * @since 4.3.0
     */
    public SkillTalent listCharBudget(int val) {
        this.listCharBudget = val;
        return this;
    }

    /**
     * 自动发现（缺省 true）：未指定技能选择时，是否把全部可用技能提供给模型。
     *
     * <p>关闭后，只有本轮有选择（输入 / 会话级选择、智能体声明的 {@code skills}、子代理继承的选择）时才提供技能；
     * 没有选择时技能清单与技能工具都不出现。有选择时行为不变（仍是「视野」而不是权限，
     * {@code skill} 可加载被选技能引用的其它技能）。运行中可热切换，下一轮生效。</p>
     *
     * @since 4.3.0
     */
    public SkillTalent discoveryEnabled(boolean val) {
        this.discoveryEnabled = val;
        return this;
    }

    /**
     * 是否开启自动发现
     *
     * @since 4.3.0
     */
    public boolean isDiscoveryEnabled() {
        return discoveryEnabled;
    }

    @Override
    public String description(Prompt prompt) {
        return CliI18n.get(AiI18n.localeOf(prompt), CliI18nKeys.SKILL_DESCRIPTION);
    }

    @Override
    public String getInstruction(Prompt prompt) {
        List<String> selected = getSelected(prompt);
        List<SkillDescriptor> listed = listed(availableSkills(selected, allowedOf(prompt)));
        Locale locale = AiI18n.localeOf(prompt);
        String preloaded = renderPreloaded(prompt);

        if (listed.isEmpty() && preloaded.isEmpty()) {
            return null;
        }

        StringBuilder sb = new StringBuilder();
        sb.append(CliI18n.get(locale, CliI18nKeys.SKILL_INSTRUCTION_HEAD)).append("\n\n");

        if (listed.isEmpty() == false) {
            if (selected.isEmpty() == false) {
                // 选定只收窄清单、不预加载时，告诉模型这是为本次对话选的，免得它判断「用不上」
                sb.append(CliI18n.get(locale, CliI18nKeys.SKILL_INSTRUCTION_SELECTED)).append("\n\n");
            }
            sb.append(renderList(listed));
        }

        if (preloaded.isEmpty() == false) {
            if (listed.isEmpty() == false) {
                sb.append("\n\n");
            }
            sb.append(CliI18n.get(locale, CliI18nKeys.SKILL_INSTRUCTION_PRELOADED_TITLE)).append("\n\n");
            sb.append(preloaded);
        }

        return sb.toString().trim();
    }

    @Override
    public Collection<FunctionTool> getTools(Prompt prompt) {
        // 有可加载的技能就提供工具：不进清单的技能（disable-model-invocation）用户点名时也要能加载
        if (availableSkills(getSelected(prompt), allowedOf(prompt)).isEmpty()) {
            return null;
        }

        return super.getTools(prompt);
    }

    @ToolMapping(name = TOOL_SKILL, description = "当任务与某个技能的描述相符时，把该技能的专门指令与资源加载到当前对话。技能必须是技能清单里的，或是用户明确点名的。")
    public ToolResult skill(@Param(value = "name", description = "技能清单里的技能标识（id），或用户明确点名的技能") String name,
                            List<String> _skills_allowed,
                            String __locale) {
        // _skills_allowed 由 toolContext 隐式注入（未设置时为 null），模型不可见。
        // 视野（_skills_selected）不约束加载：被选技能的正文里引用另一个技能时不能断链。
        SkillContent content = loadable(name, _skills_allowed);
        if (content == null && refreshOnMiss(name)) {
            // 刚安装或刚改名的技能可能还没进目录：节流重扫一次再查
            content = loadable(name, _skills_allowed);
        }

        if (content == null) {
            // 不存在、越界：同一口径（不泄露名单外的技能是否存在）
            return ToolResult.error(CliI18n.fmt(AiI18n.toLocale(__locale), CliI18nKeys.SKILL_LOAD_FAILED, "name", name));
        }

        return ToolResult.success(content.getRenderedText());
    }

    // ---------- 内部 ----------

    /**
     * 模型可加载的技能内容：目录放行（含禁用列表）+ 在可用名单内
     */
    @Nullable
    private SkillContent loadable(String name, @Nullable List<String> allowed) {
        if (name == null || name.trim().isEmpty()) {
            return null;
        }

        SkillContent content = skillCatalog.readContent(name.trim());
        if (content == null) {
            return null;
        }

        return isAllowedBy(content.getDescriptor(), allowed) ? content : null;
    }

    /**
     * 未命中时重扫目录（同一个名字 {@link #MISS_REFRESH_INTERVAL_MS} 内最多一次）：返回是否真的重扫了
     */
    private boolean refreshOnMiss(@Nullable String name) {
        if (missRefreshByName.size() > 256) {
            missRefreshByName.clear();
        }

        String key = name == null ? "" : name.trim();
        long now = clock.getAsLong();
        Long last = missRefreshByName.put(key, now);
        if (last != null && now - last < MISS_REFRESH_INTERVAL_MS) {
            missRefreshByName.put(key, last);
            return false;
        }

        try {
            skillCatalog.refresh();
            return true;
        } catch (Throwable e) {
            LOG.debug("SkillTalent: refresh on miss failed", e);
            return false;
        }
    }

    @Nullable
    private static List<String> allowedOf(@Nullable Prompt prompt) {
        return prompt == null ? null : getAllowed(prompt.attrs());
    }

    /**
     * 本轮可加载的技能（按标识排序）：在视野内、目录放行、在可用名单内
     */
    private List<SkillDescriptor> availableSkills(List<String> selected, @Nullable List<String> allowed) {
        return skillCatalog.getDescriptors().stream()
                .filter(s -> isAvailable(s, selected, allowed))
                .sorted(Comparator.comparing(SkillDescriptor::getId))
                .collect(Collectors.toList());
    }

    /** 进清单的：允许模型主动调用的 */
    private static List<SkillDescriptor> listed(List<SkillDescriptor> available) {
        return available.stream().filter(SkillDescriptor::isModelInvocable).collect(Collectors.toList());
    }

    /**
     * 视野口径：目录放行 + 在可用名单内 + 在视野内（视野为空表示不收窄；
     * 关闭自动发现时视野为空表示一个都不提供）
     */
    private boolean isAvailable(SkillDescriptor s, List<String> selected, @Nullable List<String> allowed) {
        if (discoveryEnabled == false && selected.isEmpty()) {
            return false;
        }

        return skillCatalog.isAllowed(s)
                && isAllowedBy(s, allowed)
                && (selected.isEmpty() || matchesSelected(s, selected));
    }

    /** 可用名单为 null 表示不限制 */
    private static boolean isAllowedBy(SkillDescriptor s, @Nullable List<String> allowed) {
        return allowed == null || matchesSelected(s, allowed);
    }

    /**
     * 与 {@code DefaultSkillCatalog#find} 同口径的匹配：完整 id / 短名 / 无前缀写入时的 @id
     *
     * <p>视野收窄（技能清单）与可用名单都按它判定；公开给引擎与宿主复用
     * （如检查智能体声明的技能名是否还对得上技能），免得两处口径不一致。</p>
     *
     * @param descriptor 技能描述
     * @param selected   技能标识列表（完整 id、带或不带 {@code @} 前缀、短名）
     * @since 4.2.0
     */
    public static boolean matchesSelected(SkillDescriptor descriptor, List<String> selected) {
        String id = descriptor.getId();
        String name = descriptor.getName();

        for (String item : selected) {
            if (item.equals(id) || item.equals(name)) {
                return true;
            }

            if (item.startsWith("@") == false && ("@" + item).equals(id)) {
                return true;
            }
        }

        return false;
    }

    /**
     * 渲染清单块：描述按 {@value #DESCRIPTION_MAX_CHARS} 截断；整份超出 {@link #listCharBudget} 时每条描述压成首句
     */
    private String renderList(List<SkillDescriptor> skills) {
        String full = renderList(skills, DESCRIPTION_MAX_CHARS, false);
        if (listCharBudget <= 0 || full.length() <= listCharBudget) {
            return full;
        }

        return renderList(skills, SHORT_DESCRIPTION_CHARS, true);
    }

    /** 连续空白（含换行）压成一个空格 */
    static String normalize(@Nullable String desc) {
        return desc == null ? "" : WHITESPACE.matcher(desc).replaceAll(" ").trim();
    }

    /**
     * 超出上限时截断并以「…」结尾（上限 &lt;=0 不限）；{@code sentenceOnly} 时先取首句
     */
    static String truncate(String desc, int maxChars, boolean sentenceOnly) {
        if (sentenceOnly) {
            Matcher m = SENTENCE_END.matcher(desc);
            if (m.find()) {
                desc = desc.substring(0, m.end()).trim();
            }
        }

        if (maxChars <= 0 || desc.length() <= maxChars) {
            return desc;
        }
        return desc.substring(0, maxChars).trim() + "…";
    }

    private static String renderList(List<SkillDescriptor> skills, int maxChars, boolean sentenceOnly) {
        StringBuilder sb = new StringBuilder("<available_skills>\n");
        for (SkillDescriptor s : skills) {
            sb.append("  <skill>\n");
            sb.append("    <id>").append(escapeXml(s.getId())).append("</id>\n");
            sb.append("    <name>").append(escapeXml(s.getName())).append("</name>\n");
            sb.append("    <description>").append(escapeXml(truncate(normalize(s.getDescription()), maxChars, sentenceOnly)))
                    .append("</description>\n");
            sb.append("  </skill>\n");
        }
        return sb.append("</available_skills>").toString();
    }

    /**
     * 预加载选定技能的正文（受 {@link #preloadCharLimit} 约束；缺省 0 不预加载）
     *
     * <p>选定代表用户意图，所以 {@code disable-model-invocation} 的技能也照常预加载；可用名单仍然生效。</p>
     */
    private String renderPreloaded(@Nullable Prompt prompt) {
        List<String> selected = getSelected(prompt);
        if (selected.isEmpty() || preloadCharLimit <= 0) {
            return "";
        }
        List<String> allowed = allowedOf(prompt);

        int remaining = preloadCharLimit;
        StringBuilder block = new StringBuilder();
        Set<String> done = new HashSet<>();

        for (String name : selected) {
            SkillContent content = skillCatalog.readContent(name);
            if (content == null || isAllowedBy(content.getDescriptor(), allowed) == false
                    || done.add(content.getDescriptor().getId()) == false) {
                // 不存在（或越界、重复）的选择名忽略，不报错：一个过期技能名不应打死整轮对话
                continue;
            }

            String text = content.getRenderedText().trim();
            if (text.length() > remaining) {
                // 超预算的跳过：它仍在清单里，模型可自行加载
                continue;
            }

            remaining -= text.length();
            block.append(text).append("\n\n");
        }

        return block.toString().trim();
    }

    /** 转义元素文本里的 {@code & < >}（引号在元素文本里无需转义，转了只会多占 token） */
    static String escapeXml(String str) {
        if (str == null) {
            return "";
        }
        return str.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
