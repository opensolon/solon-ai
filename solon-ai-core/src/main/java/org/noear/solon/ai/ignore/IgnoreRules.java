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
package org.noear.solon.ai.ignore;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 目录/文件名排除规则（遍历工作区的各组件共用的唯一来源）。
 *
 * <p>名字判定按固定优先级（高的先判），各名单互相独立、不做同步：</p>
 * <ol>
 *   <li>{@link #alwaysIgnored(Collection) 固定忽略}：文件与目录都生效，任何放行都不生效；</li>
 *   <li>{@link #alwaysVisible(Collection) 固定可见}（只对目录）：优先于排除表、点号隐藏与 {@code .gitignore}；</li>
 *   <li>{@link #getIgnoredNames() 排除表}（只对目录）：默认表 + {@link #ignore(Collection) 追加} − {@link #unignore(Collection) 放行}；</li>
 *   <li>点号开头的名字按 {@link #hideDotNames(boolean)} 隐藏，被放行过的名字除外。</li>
 * </ol>
 *
 * <p>名字之外还携带「是否遵守 .gitignore」开关：它按路径与仓库判定（不在 git 仓库内时以锚点目录充当仓库根），
 * 由遍历方通过 {@link #gitignoreMatcher(Path, Path)} 取得匹配器，与名字规则叠加使用。</p>
 *
 * <p>只承载「名字」（单个路径段），入参经 {@link #normalize(Collection)} 过滤；本类不可变，调整方法都返回新实例。</p>
 *
 * @author noear 2026-11-30
 * @since 4.2.0
 */
public final class IgnoreRules {

    /**
     * 官方默认排除表：只收录技术栈通用的目录名（宿主产品自己的目录由应用层自行追加）。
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
            Collections.unmodifiableSet(new HashSet<>(Arrays.asList(DEFAULT_IGNORED_NAMES))),
            Collections.<String>emptySet(), Collections.<String>emptySet(), Collections.<String>emptySet(),
            true, true);

    private static final IgnoreRules NONE = new IgnoreRules(
            Collections.<String>emptySet(),
            Collections.<String>emptySet(), Collections.<String>emptySet(), Collections.<String>emptySet(),
            false, false);

    /** 排除表 */
    private final Set<String> ignoredNames;
    /** 放行过的名字（只用于豁免点号隐藏） */
    private final Set<String> unignoredNames;
    /** 固定可见（目录） */
    private final Set<String> alwaysVisible;
    /** 固定忽略 */
    private final Set<String> alwaysIgnored;
    private final boolean hideDotNames;
    private final boolean respectGitignore;

    /** 入参必须是只读集合（派生实例之间直接共享未改动的名单） */
    private IgnoreRules(Set<String> ignoredNames, Set<String> unignoredNames, Set<String> alwaysVisible,
                        Set<String> alwaysIgnored, boolean hideDotNames, boolean respectGitignore) {
        this.ignoredNames = ignoredNames;
        this.unignoredNames = unignoredNames;
        this.alwaysVisible = alwaysVisible;
        this.alwaysIgnored = alwaysIgnored;
        this.hideDotNames = hideDotNames;
        this.respectGitignore = respectGitignore;
    }

    /**
     * 官方默认规则：默认排除表、隐藏点号名字、遵守 .gitignore。
     */
    public static IgnoreRules defaults() {
        return DEFAULTS;
    }

    /**
     * 不排除任何东西（无排除表、不隐藏点号名字、不遵守 .gitignore）。
     */
    public static IgnoreRules none() {
        return NONE;
    }

    /**
     * 官方默认排除表的只读视图（供设置页回显「内置清单」）。
     */
    public static Set<String> defaultIgnoredNames() {
        return DEFAULTS.ignoredNames;
    }

    /**
     * 开关「点号开头的名字一律隐藏」。
     *
     * <p>文件面板、代码清单需要它；终端 ls 有独立的 {@code show_hidden} 参数，所以终端关闭它。</p>
     */
    public IgnoreRules hideDotNames(boolean enabled) {
        return new IgnoreRules(ignoredNames, unignoredNames, alwaysVisible, alwaysIgnored, enabled, respectGitignore);
    }

    /**
     * 开关「遵守 .gitignore」：打开时递归遍历跳过被 {@code .gitignore} 忽略的条目，按路径直接读写不受影响。
     */
    public IgnoreRules respectGitignore(boolean enabled) {
        return new IgnoreRules(ignoredNames, unignoredNames, alwaysVisible, alwaysIgnored, hideDotNames, enabled);
    }

    /**
     * 追加排除若干名字。
     */
    public IgnoreRules ignore(Collection<String> names) {
        return new IgnoreRules(plus(ignoredNames, names), unignoredNames, alwaysVisible, alwaysIgnored,
                hideDotNames, respectGitignore);
    }

    /**
     * 从排除表放行若干名字；放行的点号名字也不再被点号隐藏。固定忽略的名字放行无效。
     */
    public IgnoreRules unignore(Collection<String> names) {
        Set<String> next = new HashSet<>(ignoredNames);
        next.removeAll(normalize(names));
        return new IgnoreRules(Collections.unmodifiableSet(next), plus(unignoredNames, names), alwaysVisible, alwaysIgnored,
                hideDotNames, respectGitignore);
    }

    /**
     * 追加固定可见的目录名（如附件目录：藏掉会让功能失效）。
     */
    public IgnoreRules alwaysVisible(Collection<String> names) {
        return new IgnoreRules(ignoredNames, unignoredNames, plus(alwaysVisible, names), alwaysIgnored,
                hideDotNames, respectGitignore);
    }

    /**
     * 追加固定忽略的名字（用户配置放行不掉）。
     */
    public IgnoreRules alwaysIgnored(Collection<String> names) {
        return new IgnoreRules(ignoredNames, unignoredNames, alwaysVisible, plus(alwaysIgnored, names),
                hideDotNames, respectGitignore);
    }

    /** 排除表（只读；不含固定忽略名单） */
    public Set<String> getIgnoredNames() {
        return ignoredNames;
    }

    /** 固定可见名单（只读） */
    public Set<String> getAlwaysVisible() {
        return alwaysVisible;
    }

    /** 固定忽略名单（只读） */
    public Set<String> getAlwaysIgnored() {
        return alwaysIgnored;
    }

    /** 是否遵守 .gitignore */
    public boolean isRespectGitignore() {
        return respectGitignore;
    }

    /**
     * 为一次遍历创建 .gitignore 匹配器，以遍历根作锚点；等同 {@code gitignoreMatcher(walkRoot, walkRoot)}。
     *
     * <p>遍历根就是工作区（或挂载）根时用它；可能只遍历其中一个子目录时用 {@link #gitignoreMatcher(Path, Path)}。</p>
     */
    public GitIgnoreMatcher gitignoreMatcher(Path walkRoot) {
        return gitignoreMatcher(walkRoot, walkRoot);
    }

    /**
     * 为一次遍历创建 .gitignore 匹配器；未开启时返回 {@link GitIgnoreMatcher#NONE}。
     *
     * @param anchor   不在 git 仓库内时充当仓库根的目录（一般是工作区或挂载根）：只读它及其下各层的 {@code .gitignore}，
     *                 使遍历其中任一子目录都用同一套规则；在仓库内时不起作用（以仓库根为准）。
     *                 为 null 或不是遍历根的上级时用遍历根
     * @param walkRoot 遍历根（用户显式指定的目录）：它本身及上级不参与「父目录被忽略」判定；可为 null
     */
    public GitIgnoreMatcher gitignoreMatcher(Path anchor, Path walkRoot) {
        if (!respectGitignore) {
            return GitIgnoreMatcher.NONE;
        }
        return GitIgnores.shared().matcher(anchor, walkRoot, alwaysVisible);
    }

    /**
     * 名字是否忽略。
     *
     * <p>固定忽略与点号隐藏对文件、目录都生效；固定可见与排除表只对目录生效
     * （名为 {@code build} 的构建脚本不会因为排除表里有 {@code build} 而被藏掉）。</p>
     *
     * @param name      单个路径段名称
     * @param directory 是否目录
     */
    public boolean isIgnored(String name, boolean directory) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        if (alwaysIgnored.contains(name)) {
            return true;
        }

        if (directory) {
            if (alwaysVisible.contains(name)) {
                return false;
            }
            if (ignoredNames.contains(name)) {
                return true;
            }
        }
        return hideDotNames && name.startsWith(".") && !unignoredNames.contains(name);
    }

    /**
     * 相对路径是否忽略（用于文件事件等拿不到类型的场景）。
     *
     * <p>中间段必然是目录；末段类型未知（如已删除），按目录、按文件都忽略才算忽略——
     * 宁可多放行一个事件，也不要漏掉可见文件的变更。</p>
     */
    public boolean isIgnoredPath(Path relative) {
        if (relative == null) {
            return false;
        }
        int last = relative.getNameCount() - 1;
        for (int i = 0; i < last; i++) {
            if (isIgnored(relative.getName(i).toString(), true)) {
                return true;
            }
        }
        if (last < 0) {
            return false;
        }
        String name = relative.getName(last).toString();
        return isIgnored(name, true) && isIgnored(name, false);
    }

    /**
     * 名字规范化：去空白、去重、丢弃不合法的项（见 {@link #isValidName(String)}）。
     */
    public static Set<String> normalize(Collection<String> names) {
        if (names == null || names.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String item : names) {
            if (item != null && isValidName(item.trim())) {
                out.add(item.trim());
            }
        }
        return out;
    }

    /**
     * 是否合法的排除名（单个路径段的字面名字）。
     *
     * <p>不合法：null/空串、{@code .}、{@code ..}、含 {@code / \}、含通配符 {@code * ? [ ] { } !}
     * （按字面匹配永远不会命中，收进来只会让人误以为生效）。应用层保存配置时可用它给出明确提示。</p>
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

    /** 追加名字；没有新名字时返回原集合（不复制） */
    private static Set<String> plus(Set<String> base, Collection<String> names) {
        Set<String> added = normalize(names);
        if (base.containsAll(added)) {
            return base;
        }
        Set<String> next = new HashSet<>(base);
        next.addAll(added);
        return Collections.unmodifiableSet(next);
    }

    @Override
    public String toString() {
        return "IgnoreRules{ignoredNames=" + ignoredNames
                + ", unignoredNames=" + unignoredNames
                + ", alwaysVisible=" + alwaysVisible
                + ", alwaysIgnored=" + alwaysIgnored
                + ", hideDotNames=" + hideDotNames
                + ", respectGitignore=" + respectGitignore + '}';
    }
}
