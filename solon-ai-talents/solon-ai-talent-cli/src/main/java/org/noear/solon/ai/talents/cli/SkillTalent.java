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
import java.util.regex.Pattern;
import java.util.regex.Matcher;
import java.util.stream.Collectors;

/**
 * 技能管理器（加载协议对齐 opencode，清单对齐 deepseek-harness）
 *
 * <ul>
 *   <li>只提供一个工具 {@code skill(name)}：加载技能正文（{@code <skill_content>}，见 {@code DefaultSkillCatalog}）；
 *       技能目录下的其它文件用文件工具按逻辑路径读取。</li>
 *   <li>技能清单只有一种形态（同 deepseek-harness）：{@code <available_skills>} 里每行 {@code - `名称`: 描述}，不分档、不搜索、不设总预算；
 *       名称能唯一定位时写短名，否则写完整标识；描述压成单行后按 {@link #catalogDescriptionMaxLength(int)} 截断；
 *       没有描述的技能不进清单（同 opencode，仍可按名字加载）。</li>
 *   <li>{@code disable-model-invocation: true} 的技能不进清单（模型不会自己想到用它），但用户点名时 {@code skill} 照常加载（同 opencode 的 {@code autoinvoke=false}）；
 *       被选定时照常进清单（选定即点名）。</li>
 *   <li>用户在消息里用 {@code $技能名} 点名的技能（同 Claude Code 消息里的 {@code /name}、pi 的 {@code /skill:name}）总是有效：
 *       不受视野、自动发现开关、{@code disable-model-invocation} 影响，指令里明确列出并要求先加载；只有可用名单与禁用列表能挡住它。</li>
 * </ul>
 *
 * <p>宿主侧控制不进入模型协议：视野（{@link #CTX_SKILLS_SELECTED}，只收窄清单）、可用名单（{@link #CTX_SKILLS_ALLOWED}，
 * 对 {@code skill} 工具与清单强制；不约束文件工具与 bash 对技能挂载点的访问）、自动发现开关（{@link #discoveryEnabled(boolean)}）、
 * 选定技能预加载（{@link #preloadCharLimit(int)}，缺省关闭）。</p>
 *
 * <p>Token 影响：清单每轮随系统指令发送（内容不变时可命中提示词缓存），成本随技能数线性增长
 * （按本机真实技能描述估算约 130 token / 个：19 个约 2.5k、100 个约 13k）。框架不在清单上兜底压缩；
 * 技能多时由宿主收窄可见范围：可用名单、智能体声明的 {@code skills}、关闭自动发现、禁用列表或按租户分开挂载。</p>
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
     * 技能工具的参数名（技能名）
     *
     * @since 4.3.0
     */
    public static final String PARAM_NAME = "name";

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
    /**
     * 清单里单条描述的缺省上限（字符，含省略号；同 deepseek-harness {@code catalogDescriptionMaxLength} 的缺省值）
     *
     * @since 4.3.0
     */
    public static final int DEFAULT_CATALOG_DESCRIPTION_MAX_LENGTH = 500;

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private volatile SkillCatalog skillCatalog;

    /**
     * 选定技能的预加载字符预算（缺省 0 = 不预加载）
     * <p>
     * 大于 0 时，把选定技能的正文（{@code <skill_content>}）放进本轮指令，超预算的技能跳过（仍在清单里，模型可自行加载）。
     * 预加载每一轮都会占上下文，所以缺省关闭：选定只收窄清单，并提示模型动手前先加载。
     */
    private int preloadCharLimit = 0;
    /** 清单里单条描述的上限（字符，含省略号） */
    private volatile int catalogDescriptionMaxLength = DEFAULT_CATALOG_DESCRIPTION_MAX_LENGTH;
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
     * @deprecated 4.3.0 技能清单不再按数量分档（只有一种形态），此方法不再起作用；
     * 技能多时由宿主收窄可见范围（可用名单、智能体声明的 {@code skills}、{@link #discoveryEnabled(boolean)}）
     */
    @Deprecated
    public SkillTalent summaryThreshold(int val) {
        warnThresholdIgnored("summaryThreshold");
        return this;
    }

    /**
     * @deprecated 4.3.0 技能清单不再按数量分档（只有一种形态），此方法不再起作用；
     * 技能多时由宿主收窄可见范围（可用名单、智能体声明的 {@code skills}、{@link #discoveryEnabled(boolean)}）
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
            LOG.warn("SkillTalent.{} is ignored since 4.3.0: the skill list has a single form (no SUMMARY/LIST/SEARCH modes); "
                    + "with many skills, narrow them on the host side (allowed list, agent-declared skills, discoveryEnabled(false))", method);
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
     * 清单里单条描述的上限（字符，缺省 {@value #DEFAULT_CATALOG_DESCRIPTION_MAX_LENGTH}，最小 3；同 deepseek-harness 的
     * {@code catalogDescriptionMaxLength}）：描述先把连续空白压成一个空格，超出时截到上限减 3 再加 {@code ...}。
     *
     * <p>只限单条描述，不限技能个数：清单成本随技能数和这个上限增长。</p>
     *
     * @throws IllegalArgumentException 小于 3 时
     * @since 4.3.0
     */
    public SkillTalent catalogDescriptionMaxLength(int val) {
        if (val < 3) {
            throw new IllegalArgumentException("catalogDescriptionMaxLength must be greater than or equal to 3");
        }
        this.catalogDescriptionMaxLength = val;
        return this;
    }

    /**
     * 清单里单条描述的上限
     *
     * @since 4.3.0
     */
    public int getCatalogDescriptionMaxLength() {
        return catalogDescriptionMaxLength;
    }

    /**
     * 自动发现（缺省 true）：未指定技能选择时，是否在指令里列出全部可用技能。
     *
     * <p>关闭后只影响清单：本轮有选择（输入 / 会话级选择、智能体声明的 {@code skills}、子代理继承的选择）时只列选中的，
     * 没有选择时不列清单（模型不会自己想到用技能）。显式指定的技能始终有效：选中的照常列出，
     * 用户用 {@code $技能名} 点名的照常提示加载，{@code skill} 工具照常提供（同 pi 的 {@code --no-skills}：
     * 关闭的是发现，不是显式指定）。运行中可热切换，下一轮生效。</p>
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
        List<String> allowed = allowedOf(prompt);
        List<SkillDescriptor> listed = listed(availableSkills(selected, allowed), selected);
        List<SkillDescriptor> mentioned = mentionedSkills(prompt, allowed);
        Locale locale = AiI18n.localeOf(prompt);
        String preloaded = renderPreloaded(prompt);

        if (listed.isEmpty() && mentioned.isEmpty() && preloaded.isEmpty()) {
            return null;
        }

        // 结构同 deepseek-harness 的清单模板：引导语、清单、用法说明；之后是点名提示与预加载正文。各段之间空一行
        List<String> parts = new ArrayList<>();

        if (listed.isEmpty() == false) {
            parts.add(CliI18n.get(locale, CliI18nKeys.SKILL_INSTRUCTION_HEAD));
            parts.add(renderList(listed));
            if (selected.isEmpty() == false) {
                // 选定只收窄清单、不预加载时，告诉模型这是为本次对话选的，免得它判断「用不上」（放在清单后，不打断「如下：」与清单）
                parts.add(CliI18n.get(locale, CliI18nKeys.SKILL_INSTRUCTION_SELECTED));
            }
        }

        if (listed.isEmpty() == false || preloaded.isEmpty() == false) {
            // 用法说明讲的是清单（只点名、没有清单时不需要）
            parts.add(CliI18n.get(locale, CliI18nKeys.SKILL_INSTRUCTION_GUIDE));
        }

        if (mentioned.isEmpty() == false) {
            // 用户在消息里点名的技能：不论是否在清单里（自动发现关闭、隐藏技能、视野外）都明确要求先加载
            String names = mentioned.stream().map(s -> "`" + escapeName(catalogName(s)) + "`").collect(Collectors.joining(", "));
            parts.add(CliI18n.fmt(locale, CliI18nKeys.SKILL_INSTRUCTION_MENTIONED, "names", names));
        }

        if (preloaded.isEmpty() == false) {
            parts.add(CliI18n.get(locale, CliI18nKeys.SKILL_INSTRUCTION_PRELOADED_TITLE));
            parts.add(preloaded);
        }

        return String.join("\n\n", parts).trim();
    }

    @Override
    public Collection<FunctionTool> getTools(Prompt prompt) {
        // 有可加载的技能就提供工具（不看视野与自动发现开关）：用户点名的技能（隐藏的、清单外的）任何时候都要能加载
        List<String> allowed = allowedOf(prompt);
        if (skillCatalog.getDescriptors().stream().noneMatch(s -> skillCatalog.isAllowed(s) && isAllowedBy(s, allowed))) {
            return null;
        }

        return super.getTools(prompt);
    }

    @ToolMapping(name = TOOL_SKILL, description = "当任务与某个技能的描述相符时，把该技能的专门指令与资源加载到当前对话。技能必须是技能清单里的，或是用户明确点名的。")
    public ToolResult skill(@Param(value = PARAM_NAME, description = "技能清单里写的技能名（照抄），或用户明确点名的技能") String name,
                            List<String> _skills_allowed,
                            String __locale) {
        // _skills_allowed 由 toolContext 隐式注入（未设置时为 null），模型不可见。
        // 视野（_skills_selected）不约束加载：被选技能的正文里引用另一个技能时不能断链。
        SkillContent content = loadable(name, _skills_allowed);
        if (content == null && refreshOnMiss(name)) {
            // 刚安装或刚改名的技能可能还没进目录：节流重扫一次再查
            content = loadable(name, _skills_allowed);
        }

        List<String> candidates = content == null ? ambiguousCandidates(name, _skills_allowed) : Collections.emptyList();
        if (candidates.size() == 1) {
            // 短名在整个目录里重名，但模型可加载的只有一个（其余被禁用或在可用名单外）：就是它
            content = loadable(candidates.get(0), _skills_allowed);
        }

        if (content == null) {
            Locale locale = AiI18n.toLocale(__locale);
            if (candidates.size() > 1) {
                // 短名重名时目录不按短名解析：给出可加载的完整标识（只列模型本来就能加载的，不泄露名单外技能）
                return ToolResult.error(CliI18n.fmt(locale, CliI18nKeys.SKILL_LOAD_AMBIGUOUS,
                        "name", name, "ids", String.join(", ", candidates)));
            }
            // 不存在、越界：同一口径（不泄露名单外的技能是否存在）
            return ToolResult.error(CliI18n.fmt(locale, CliI18nKeys.SKILL_LOAD_FAILED, "name", name));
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
     * 与 {@code name} 同短名、且模型可加载的技能标识（按标识排序）。清单只在短名唯一时写短名，
     * 但用户照短名点名、或会话中途装了同名技能时，模型仍可能拿短名来加载
     */
    private List<String> ambiguousCandidates(@Nullable String name, @Nullable List<String> allowed) {
        if (name == null || name.trim().isEmpty()) {
            return Collections.emptyList();
        }

        String key = name.trim();
        return skillCatalog.getDescriptors().stream()
                .filter(s -> key.equals(s.getName()) && skillCatalog.isAllowed(s) && isAllowedBy(s, allowed))
                .map(SkillDescriptor::getId)
                .sorted()
                .collect(Collectors.toList());
    }

    /** 用户消息里的技能点名：{@code $名字}，{@code $} 前是开头、空白或标点（{@code a$b}、{@code \\$x} 不算） */
    private static final Pattern MENTION = Pattern.compile("(?<![\\p{L}\\p{N}_$\\\\])\\$([^\\s,，。；;:：、!?！？()\\[\\]{}'\"“”‘’<>`$]+)");

    /**
     * 本轮用户消息里用 {@code $名字} 点名、且可加载的技能（按出现顺序去重）。名字解析同 {@code skill} 工具：
     * 完整标识、唯一短名；短名重名时可加载的都算。解析不到技能的 {@code $xxx}（如 {@code $HOME}、{@code $1}）忽略。
     */
    private List<SkillDescriptor> mentionedSkills(@Nullable Prompt prompt, @Nullable List<String> allowed) {
        String text = prompt == null ? null : prompt.getUserContent();
        if (text == null || text.indexOf('$') < 0) {
            return Collections.emptyList();
        }

        Map<String, SkillDescriptor> found = new LinkedHashMap<>();
        Matcher m = MENTION.matcher(text);
        while (m.find()) {
            String name = TRAILING_PUNCT.matcher(m.group(1)).replaceAll("");
            if (name.isEmpty()) {
                continue;
            }

            SkillDescriptor one = skillCatalog.getDescriptor(name);
            if (one != null) {
                if (skillCatalog.isAllowed(one) && isAllowedBy(one, allowed)) {
                    found.putIfAbsent(one.getId(), one);
                }
                continue;
            }

            for (SkillDescriptor s : skillCatalog.getDescriptors()) {
                if (name.equals(s.getName()) && skillCatalog.isAllowed(s) && isAllowedBy(s, allowed)) {
                    found.putIfAbsent(s.getId(), s);
                }
            }
        }

        return new ArrayList<>(found.values());
    }

    /** 点名后紧跟的句末标点（{@code $demo.}、{@code $demo...}）不算名字 */
    private static final Pattern TRAILING_PUNCT = Pattern.compile("[.。…]+$");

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

    /**
     * 进清单的技能。没有选定时只列允许模型主动调用、且有描述的（没有描述模型无从判断何时用，同 opencode；
     * 它仍可按名字加载）；有选定时可用技能就是选定的那些，全部列出：选定（输入框技能选择器、会话级选择、
     * 智能体声明）是人的明确意图，相当于点名，{@code disable-model-invocation} 或没有描述的技能也要让模型知道
     */
    private static List<SkillDescriptor> listed(List<SkillDescriptor> available, List<String> selected) {
        if (selected.isEmpty() == false) {
            return available;
        }
        return available.stream()
                .filter(s -> s.isModelInvocable() && hasDescription(s))
                .collect(Collectors.toList());
    }

    private static boolean hasDescription(SkillDescriptor s) {
        return s.getDescription() != null && s.getDescription().trim().isEmpty() == false;
    }

    /**
     * 权限规则匹配技能时用的名字：调用时写的名字，加上它在目录里对应技能的完整标识与短名
     * （短名重名时同名的都算）。规则写完整标识或短名，模型无论用哪种写法调用都能命中，换个写法绕不过拒绝规则。
     *
     * @param catalog 技能目录
     * @param name    {@code skill} 工具调用时写的名字
     * @since 4.3.0
     */
    public static List<String> permissionNames(SkillCatalog catalog, @Nullable String name) {
        if (name == null || name.trim().isEmpty()) {
            return Collections.emptyList();
        }

        String key = name.trim();
        Set<String> names = new LinkedHashSet<>();
        names.add(key);
        if (catalog != null) {
            SkillDescriptor one = catalog.getDescriptor(key);
            if (one != null) {
                names.add(one.getId());
                names.add(one.getName());
            }
            for (SkillDescriptor s : catalog.getDescriptors()) {
                if (key.equals(s.getName()) || key.equals(s.getId())) {
                    names.add(s.getId());
                    names.add(s.getName());
                }
            }
        }
        return new ArrayList<>(names);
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
     * 清单里的描述（同 deepseek-harness 的 {@code catalogDescription}）：连续空白（含换行）压成一个空格；
     * 超过 {@code maxLength} 时截到 {@code maxLength - 3} 再加 {@code ...}，总长不超过 {@code maxLength}
     */
    static String catalogDescription(@Nullable String value, int maxLength) {
        String normalized = value == null ? "" : WHITESPACE.matcher(value).replaceAll(" ").trim();
        return normalized.length() <= maxLength ? normalized : normalized.substring(0, maxLength - 3) + "...";
    }

    /**
     * 渲染清单块（同 deepseek-harness 的 {@code renderCatalogEntries}）：全量，不设总预算，每行 {@code - `名称`: 描述}
     */
    private String renderList(List<SkillDescriptor> skills) {
        int maxLength = catalogDescriptionMaxLength;
        StringBuilder sb = new StringBuilder("<available_skills>\n");
        for (SkillDescriptor s : skills) {
            String description = catalogDescription(s.getDescription(), maxLength);
            sb.append("- `").append(escapeName(catalogName(s))).append('`');
            if (description.isEmpty() == false) {
                // 没有描述（只在被选定时才会列出）就只写名字，不留空的冒号
                sb.append(": ").append(escapeXml(description));
            }
            sb.append('\n');
        }
        return sb.append("</available_skills>").toString();
    }

    private String catalogName(SkillDescriptor s) {
        return referenceName(skillCatalog, s);
    }

    /**
     * 引用一个技能时该写的名字：短名经目录能唯一定位到这个技能时写短名（省 token），否则写完整标识
     * （短名重名时目录不按短名解析；嵌套技能的名称可能被别的挂载标识截走）。
     *
     * <p>技能清单、宿主的 {@code $技能名} 补全都按它写，照抄给 {@code skill} 工具就能加载到同一个技能。</p>
     *
     * @since 4.3.0
     */
    public static String referenceName(SkillCatalog catalog, SkillDescriptor s) {
        String name = s.getName();
        if (name != null && name.isEmpty() == false && name.equals(s.getId()) == false) {
            SkillDescriptor byName = catalog.getDescriptor(name);
            if (byName != null && s.getId().equals(byName.getId())) {
                return name;
            }
        }
        return s.getId();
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
        List<SkillDescriptor> available = availableSkills(selected, allowedOf(prompt));

        int remaining = preloadCharLimit;
        StringBuilder block = new StringBuilder();
        Set<String> done = new HashSet<>();

        // 按选择的顺序（预算先给排在前面的），每个选择名与清单同口径匹配（短名重名时匹配到的都算，与清单一致）
        for (String name : selected) {
            for (SkillDescriptor s : available) {
                if (matchesSelected(s, Collections.singletonList(name)) == false || done.add(s.getId()) == false) {
                    continue;
                }

                SkillContent content = skillCatalog.readContent(s.getId());
                if (content == null) {
                    // 读取失败的忽略，不报错：一个坏技能不应打死整轮对话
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
        }

        return block.toString().trim();
    }


    /**
     * 清单里的技能名只转义 {@code < >}（防止打开或关闭外层标签）；不转义 {@code &}：名字要被模型照抄去加载，
     * 写成 {@code &amp;} 就对不上了（目录名里出现 {@code &} 并不罕见）
     */
    static String escapeName(String str) {
        return str == null ? "" : str.replace("<", "&lt;").replace(">", "&gt;");
    }

    /** 转义元素文本里的 {@code & < >}（引号在元素文本里无需转义，转了只会多占 token） */
    static String escapeXml(String str) {
        if (str == null) {
            return "";
        }
        return str.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
