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
package org.noear.solon.ai.util;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 目录/文件名排除规则的唯一来源。
 *
 * <p>此前各模块（终端工具、代码清单、技能采样、文件面板、文件监听……）各自维护一份排除表，
 * 彼此口径不一致，最典型的两类事故：</p>
 * <ul>
 *   <li>展示侧与监听侧分叉，出现「树里看得见、但改动永远不推送」的静默不刷新；</li>
 *   <li>终端工具放行 {@code .files} 白名单，代码清单却按「点号开头一律忽略」处理。</li>
 * </ul>
 *
 * <p>名字分三类，判定优先级固定（高的先判）：</p>
 * <ol>
 *   <li>{@link #alwaysIgnored(Collection) 固定忽略}：任何放行都不生效；</li>
 *   <li>{@link #alwaysVisible(Collection) 固定可见}：优先于排除表与「点号开头即隐藏」；</li>
 *   <li>{@link #getIgnoredNames() 排除表}：可被 {@link #unignore(Collection)} 放行、被 {@link #ignore(Collection)} 追加；</li>
 *   <li>以上都没命中时，点号开头的名字按 {@link #hideDotNames(boolean)} 决定是否隐藏。</li>
 * </ol>
 *
 * <p>名字规则之外，还携带「是否遵守 .gitignore」开关（{@link #respectGitignore(boolean)}）：
 * 它按路径与仓库判定，由遍历方通过 {@link #gitignoreMatcher(Path)} 取得匹配器，与名字规则叠加使用。</p>
 *
 * <p>本类是<b>不可变</b>的：所有调整方法都返回新实例，便于引擎持有后整体热替换，
 * 不会出现「改了共享引用、其它使用者跟着变」的隐式耦合。</p>
 *
 * <p><b>只承载「名字」，不承载路径</b>：所有入参都会经 {@link #normalize(Collection)} 过滤，
 * 含路径分隔符的项会被丢弃。需要按路径判定时用 {@link #isIgnoredPath(Path)}，它逐段按名字判。</p>
 *
 * @author noear 2026-11-30
 */
public final class IgnoreRules {

    /**
     * 官方默认排除表（构建产物、依赖目录、IDE 元数据）。
     *
     * <p>这是<b>唯一</b>的默认出处：应用层不再各自抄一份，需要差异时用
     * {@link #unignore(Collection)} / {@link #ignore(Collection)} 在实例上表达。</p>
     *
     * <p>只收录<b>技术栈通用</b>的目录名。宿主产品自己的配置目录（如某个应用的状态目录）
     * 不在框架的认知范围内，由应用层通过 {@link #ignore(Collection)} / {@link #alwaysIgnored(Collection)}
     * 自行注入。</p>
     */
    private static final String[] DEFAULT_IGNORED_NAMES = {
            // 版本控制 & 构建工具
            ".git", ".svn", ".hg", ".gradle", ".mvn",
            // 运行时缓存
            ".pytest_cache", "__pycache__",
            // 依赖目录
            ".venv", "venv", "node_modules", "vendor",
            // 构建输出
            "target", "build", "dist", "coverage"
    };

    private static final IgnoreRules DEFAULTS = new IgnoreRules(
            new HashSet<String>(Arrays.asList(DEFAULT_IGNORED_NAMES)),
            Collections.<String>emptySet(),
            Collections.<String>emptySet(),
            true,
            true);

    /** 排除表（会被 {@link #unignore(Collection)} 放行、{@link #ignore(Collection)} 追加） */
    private final Set<String> ignoredNames;
    /** 固定可见名单（优先于排除表与点号隐藏） */
    private final Set<String> alwaysVisible;
    /** 固定忽略名单（优先于一切放行） */
    private final Set<String> alwaysIgnored;
    /** 是否把点号开头的名字一律视为隐藏（默认规则打开；“只给名字”的兼容构造关闭） */
    private final boolean hideDotNames;
    /** 是否遵守 .gitignore（默认规则打开；“只给名字”的兼容构造关闭） */
    private final boolean respectGitignore;

    private IgnoreRules(Set<String> ignoredNames, Set<String> alwaysVisible,
                        Set<String> alwaysIgnored, boolean hideDotNames, boolean respectGitignore) {
        this.ignoredNames = Collections.unmodifiableSet(ignoredNames);
        this.alwaysVisible = Collections.unmodifiableSet(alwaysVisible);
        this.alwaysIgnored = Collections.unmodifiableSet(alwaysIgnored);
        this.hideDotNames = hideDotNames;
        this.respectGitignore = respectGitignore;
    }

    /**
     * 官方默认规则（默认排除表，无放行、无追加）。
     */
    public static IgnoreRules defaults() {
        return DEFAULTS;
    }

    /**
     * 官方默认排除表的只读快照（供设置页回显「内置清单」）。
     */
    public static Set<String> defaultIgnoredNames() {
        return DEFAULTS.ignoredNames;
    }

    /**
     * “只按名字排除”的兼容构造：不含默认表、不把点号名称视为隐藏、不遵守 .gitignore。
     *
     * <p>给只关心「忽略这几个名字」的调用方（如测试里的空表、旧接口传入的裸名字集合）使用，
     * 行为与旧的单纯名字集合一致。<b>注意它不包含</b> {@link #defaults()} 的默认表。</p>
     */
    public static IgnoreRules fromNames(Collection<String> names) {
        return new IgnoreRules(new HashSet<>(normalize(names)),
                Collections.<String>emptySet(),
                Collections.<String>emptySet(),
                false,
                false);
    }

    /**
     * 开关“点号开头的名字一律视为隐藏”。
     *
     * <p>文件面板/代码清单需要它（把 .env、.cache 之类默认藏起来）；
     * 而终端 ls 有独立的 {@code show_hidden} 参数，不能在这里提前把点号名排掉，否则参数会失效。</p>
     */
    public IgnoreRules hideDotNames(boolean enabled) {
        return new IgnoreRules(new HashSet<>(ignoredNames), alwaysVisible, alwaysIgnored, enabled, respectGitignore);
    }

    /**
     * 开关「遵守 .gitignore」（参照 ripgrep / opencode / deepseek-harness 的搜索默认行为）。
     *
     * <p>打开时，递归遍历（AI 的 ls/grep/glob、代码清单扫描、全文索引、文件搜索）跳过被
     * {@code .gitignore} 忽略的条目；按路径直接读写不受影响。具体判定见 {@link GitIgnores}。</p>
     */
    public IgnoreRules respectGitignore(boolean enabled) {
        return new IgnoreRules(new HashSet<>(ignoredNames), alwaysVisible, alwaysIgnored, hideDotNames, enabled);
    }

    /**
     * 是否遵守 .gitignore。
     */
    public boolean isRespectGitignore() {
        return respectGitignore;
    }

    /**
     * 为一次遍历创建 .gitignore 匹配器；未开启时返回 {@link GitIgnores#NONE}。
     *
     * <p>{@link #getAlwaysVisible() 固定可见} 的目录优先于 .gitignore（如附件目录即使被写进
     * .gitignore 也照常可见、可搜）。</p>
     *
     * @param walkRoot 遍历根（用户显式指定的目录）：它本身及上级不参与「父目录被忽略」判定；可为 null
     */
    public GitIgnores.Matcher gitignoreMatcher(Path walkRoot) {
        if (!respectGitignore) {
            return GitIgnores.NONE;
        }
        return GitIgnores.shared().matcher(walkRoot, alwaysVisible);
    }

    /**
     * 追加排除若干名字（对应设置里的「勾选隐藏」/「自定义追加」）。
     *
     * <p>与 {@link #unignore(Collection)} 反向。</p>
     *
     * @param names 要额外排除的名字；null 或空表示不调整
     */
    public IgnoreRules ignore(Collection<String> names) {
        Set<String> next = new HashSet<>(ignoredNames);
        next.addAll(normalize(names));
        Set<String> visible = new HashSet<>(alwaysVisible);
        visible.removeAll(next);
        return new IgnoreRules(next, visible, alwaysIgnored, hideDotNames, respectGitignore);
    }

    /**
     * 从排除表放行若干名字（对应设置里的「取消勾选显示」）。
     *
     * <p>与 {@link #ignore(Collection)} 反向。放行只对<b>排除表</b>生效，
     * {@link #alwaysIgnored(Collection)} 里的名字放行不掉。</p>
     *
     * @param names 要放行的名字；null 或空表示不调整
     */
    public IgnoreRules unignore(Collection<String> names) {
        Set<String> next = new HashSet<>(ignoredNames);
        next.removeAll(normalize(names));
        // 固定忽略项放行不掉，排除表里也要保留（保持 getIgnoredNames 含固定忽略项的约定）
        next.addAll(alwaysIgnored);
        // 放行的点号目录仍需进白名单，否则依旧会被「点号开头即隐藏」拦下
        Set<String> visible = new HashSet<>(alwaysVisible);
        for (String name : normalize(names)) {
            if (name.startsWith(".")) {
                visible.add(name);
            }
        }
        visible.removeAll(next);
        return new IgnoreRules(next, visible, alwaysIgnored, hideDotNames, respectGitignore);
    }

    /**
     * 固定可见名单：优先于排除表与「点号开头即隐藏」规则。
     *
     * <p>用于附件目录这类<b>功能目录</b>——它们被藏掉会直接导致功能不可用。
     * 与 {@link #alwaysIgnored(Collection)} 反向。</p>
     */
    public IgnoreRules alwaysVisible(Collection<String> names) {
        Set<String> visible = new HashSet<>(alwaysVisible);
        visible.addAll(normalize(names));
        // 固定忽略优先于固定可见
        visible.removeAll(alwaysIgnored);
        Set<String> next = new HashSet<>(ignoredNames);
        next.removeAll(visible);
        return new IgnoreRules(next, visible, alwaysIgnored, hideDotNames, respectGitignore);
    }

    /**
     * 固定忽略名单：无论应用层怎么放行都保持排除。
     *
     * <p>用于自身状态目录这类<b>不该被用户配置打开</b>的名字。
     * 与 {@link #alwaysVisible(Collection)} 反向。</p>
     */
    public IgnoreRules alwaysIgnored(Collection<String> names) {
        Set<String> added = normalize(names);
        // 与已有固定忽略名单合并（多处叠加时不能互相覆盖）
        Set<String> fixed = new HashSet<>(alwaysIgnored);
        fixed.addAll(added);
        Set<String> next = new HashSet<>(ignoredNames);
        next.addAll(fixed);
        Set<String> visible = new HashSet<>(alwaysVisible);
        visible.removeAll(next);
        return new IgnoreRules(next, visible, fixed, hideDotNames, respectGitignore);
    }

    /**
     * 当前生效的排除表（只读）。
     *
     * <p>含默认表项与 {@link #alwaysIgnored(Collection)} 项，<b>不含</b> {@link #alwaysVisible(Collection)}。</p>
     */
    public Set<String> getIgnoredNames() {
        return ignoredNames;
    }

    /**
     * 固定可见名单（只读）。
     */
    public Set<String> getAlwaysVisible() {
        return alwaysVisible;
    }

    /**
     * 固定忽略名单（只读；应用层放行不生效）。
     */
    public Set<String> getAlwaysIgnored() {
        return alwaysIgnored;
    }

    /**
     * 名称是否忽略（按目录判定，用于删除事件等拿不到类型的场景）。
     *
     * @param name 单个路径段名称
     */
    public boolean isIgnored(String name) {
        return isIgnored(name, true);
    }

    /**
     * 名称是否忽略。
     *
     * @param name      单个路径段名称
     * @param directory 是否目录节点（固定可见名单只对目录生效）
     */
    public boolean isIgnored(String name, boolean directory) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        if (alwaysIgnored.contains(name)) {
            return true;
        }
        if (directory && alwaysVisible.contains(name)) {
            return false;
        }
        if (ignoredNames.contains(name)) {
            return true;
        }
        return hideDotNames && name.startsWith(".");
    }

    /**
     * 相对路径是否忽略：任一路径段命中即忽略。
     *
     * <p>中间段必然是目录，末段类型未知（删除后无法 stat），按目录规则判断，
     * 使固定可见目录自身的创建/删除事件也能通过。</p>
     *
     * @param relative 相对于规则根的路径
     */
    public boolean isIgnoredPath(Path relative) {
        if (relative == null) {
            return false;
        }
        for (Path segment : relative) {
            if (isIgnored(segment.toString())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 名称规范化：去空白、丢空串、去重、丢弃含路径分隔符、{@code ..} 或通配符的非法项。
     *
     * <p>排除表只承载「字面名字」，不允许出现路径片段（否则会把整段相对路径误当成名字），
     * 也不支持通配符（{@code * ? [ ] { } !}，按字面匹配永远不会命中，收进来只会让人误以为生效）。</p>
     */
    public static Set<String> normalize(Collection<String> names) {
        if (names == null || names.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String item : names) {
            if (item == null) {
                continue;
            }
            String name = item.trim();
            if (!isValidName(name)) {
                continue;
            }
            out.add(name);
        }
        return out;
    }

    /**
     * 是否合法的排除名（单个路径段的字面名字）。
     *
     * <p>不合法：null/空串、{@code .}、{@code ..}、含 {@code / \}、含通配符 {@code * ? [ ] { } !}。
     * 应用层保存配置时可以用它给出明确提示，而不是静默丢弃。</p>
     *
     * @param name 已去除首尾空白的名字
     */
    public static boolean isValidName(String name) {
        if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            if ("/\\*?[]{}!".indexOf(name.charAt(i)) >= 0) {
                return false;
            }
        }
        return true;
    }

    @Override
    public String toString() {
        return "IgnoreRules{ignoredNames=" + ignoredNames.size()
                + ", alwaysVisible=" + alwaysVisible
                + ", alwaysIgnored=" + alwaysIgnored
                + ", hideDotNames=" + hideDotNames
                + ", respectGitignore=" + respectGitignore + '}';
    }
}
