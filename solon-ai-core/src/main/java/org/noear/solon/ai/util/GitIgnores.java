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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 按 git 的规则判定文件是否被 {@code .gitignore} 忽略（纯 Java，不依赖 git 命令或 JGit）。
 *
 * <p>对外只通过 {@link IgnoreRules#gitignoreMatcher(Path)} 取得 {@link Matcher} 使用。</p>
 *
 * <p><b>规则来源</b>（优先级由高到低）：从路径所在目录一路到仓库根的各层 {@code .gitignore}
 * （深层覆盖上层），最后是 {@code <仓库>/.git/info/exclude}。不读全局 {@code core.excludesFile}。</p>
 *
 * <p><b>生效范围</b>：只在 git 仓库内生效（向上能找到 {@code .git} 目录或 {@code gitdir:} 文件），
 * 与 ripgrep 的默认行为一致；不在仓库里的路径一律不忽略。进入自带 {@code .git} 的子目录（嵌套仓库、子模块）后
 * 规则从该仓库的根重新计算，但子仓库目录本身是否被忽略仍由外层仓库决定。</p>
 *
 * <p><b>父目录被忽略时子项一律忽略</b>，取反规则也放不回来（与 git 一致）。</p>
 *
 * <p><b>缓存</b>：规则文件的解析结果进程内共享，每次取用时比对修改时间与大小，改了 {@code .gitignore}
 * 下一次遍历立即生效；匹配器内按目录记忆「规则栈 + 是否被忽略」，每个文件只需一次查表加本层匹配。</p>
 *
 * @author noear 2026-11-30
 * @since 4.2.0
 */
public final class GitIgnores {
    /** 单个规则文件的读取上限：超过按空处理（正常的 .gitignore 远小于此） */
    private static final long MAX_FILE_SIZE = 1024 * 1024;
    /** 规则文件缓存的条数上限：超过整体清空（只是缓存，清空后按需重读） */
    private static final int MAX_CACHED_FILES = 4096;

    private static final GitIgnores SHARED = new GitIgnores();

    /** 不做任何过滤的匹配器（关闭「遵守 .gitignore」时使用） */
    static final Matcher NONE = new Matcher() {
        @Override
        public boolean isIgnored(Path path, boolean directory) {
            return false;
        }
    };

    private final Map<Path, Cached> cache = new ConcurrentHashMap<>();

    private GitIgnores() {
    }

    /** 进程级共享实例（规则文件缓存带修改时间校验，可安全共享） */
    static GitIgnores shared() {
        return SHARED;
    }

    /**
     * 为一次遍历创建匹配器。
     *
     * @param walkRoot          遍历根（用户显式指定的目录）：它本身及其上级目录不参与「父目录被忽略」判定，
     *                          与 ripgrep 对显式路径的处理一致；为 null 时检查全部上级
     * @param alwaysVisibleDirs 始终可见的目录名（如附件目录），优先于 {@code .gitignore}；可为 null
     */
    Matcher matcher(Path walkRoot, Collection<String> alwaysVisibleDirs) {
        Path root = walkRoot == null ? null : walkRoot.toAbsolutePath().normalize();
        Set<String> visible = (alwaysVisibleDirs == null || alwaysVisibleDirs.isEmpty())
                ? Collections.<String>emptySet() : new HashSet<>(alwaysVisibleDirs);
        return new WalkMatcher(root, visible);
    }

    /**
     * 匹配器：只在一次遍历内使用（按目录记忆，目录内容在遍历后的变化不会被感知），非线程安全。
     */
    public interface Matcher {
        /**
         * @param path      要判定的路径（相对路径按当前目录解析）
         * @param directory 是否目录
         */
        boolean isIgnored(Path path, boolean directory);
    }

    // ---------------------------------------------------------------- 规则文件缓存

    GitIgnoreFile load(Path file) {
        // 绝大多数目录没有规则文件：先用不抛异常的 File.isFile 判断（NIO 对不存在的文件会建异常，开销高一个量级）
        if (!file.toFile().isFile()) {
            if (!cache.isEmpty()) {
                cache.remove(file);
            }
            return GitIgnoreFile.EMPTY;
        }
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(file, BasicFileAttributes.class);
        } catch (IOException | RuntimeException e) {
            cache.remove(file);
            return GitIgnoreFile.EMPTY;
        }
        if (!attrs.isRegularFile() || attrs.size() > MAX_FILE_SIZE) {
            cache.remove(file);
            return GitIgnoreFile.EMPTY;
        }
        long mtime = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS);
        long size = attrs.size();
        Cached cached = cache.get(file);
        if (cached != null && cached.mtime == mtime && cached.size == size) {
            return cached.file;
        }
        GitIgnoreFile parsed;
        try {
            parsed = GitIgnoreFile.parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            parsed = GitIgnoreFile.EMPTY;
        }
        if (cache.size() >= MAX_CACHED_FILES) {
            cache.clear();
        }
        cache.put(file, new Cached(mtime, size, parsed));
        return parsed;
    }

    private static final class Cached {
        final long mtime;
        final long size;
        final GitIgnoreFile file;

        Cached(long mtime, long size, GitIgnoreFile file) {
            this.mtime = mtime;
            this.size = size;
            this.file = file;
        }
    }

    // ---------------------------------------------------------------- 仓库

    /**
     * 解析 {@code <root>/.git} 得到 {@code info/exclude}：目录即 git 目录；文件则读 {@code gitdir:}（worktree / 子模块），
     * worktree 的 {@code info/exclude} 在公共目录（{@code commondir}）下。拿不到 git 目录时返回 null。
     */
    static Path excludeFileOf(Path root, Path dotGit) {
        Path gitDir = null;
        try {
            if (Files.isDirectory(dotGit, LinkOption.NOFOLLOW_LINKS)) {
                gitDir = dotGit;
            } else if (Files.isRegularFile(dotGit, LinkOption.NOFOLLOW_LINKS)) {
                String text = firstLine(dotGit);
                if (text != null && text.startsWith("gitdir:")) {
                    gitDir = root.resolve(text.substring("gitdir:".length()).trim()).normalize();
                }
            }
            if (gitDir != null) {
                Path commonDirFile = gitDir.resolve("commondir");
                if (Files.isRegularFile(commonDirFile)) {
                    String common = firstLine(commonDirFile);
                    if (common != null && !common.trim().isEmpty()) {
                        gitDir = gitDir.resolve(common.trim()).normalize();
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            gitDir = null;
        }
        return gitDir == null ? null : gitDir.resolve("info").resolve("exclude");
    }

    private static String firstLine(Path file) throws IOException {
        if (Files.size(file) > 64 * 1024) {
            return null;
        }
        String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        int idx = text.indexOf('\n');
        String line = idx < 0 ? text : text.substring(0, idx);
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
    }

    // ---------------------------------------------------------------- 匹配器

    /** 规则栈的一层：一个规则文件 + 它所在目录相对仓库根的前缀长度（用于截出相对路径） */
    private static final class Layer {
        final GitIgnoreFile file;
        final int baseLen;
        final Layer next;

        Layer(GitIgnoreFile file, int baseLen, Layer next) {
            this.file = file;
            this.baseLen = baseLen;
            this.next = next;
        }
    }

    /** 一个目录的记忆结果 */
    private static final class DirInfo {
        /** 子项相对仓库根的前缀（如 {@code "a/b/"}；仓库根为 {@code ""}）；不在仓库里时为 null */
        final String childPrefix;
        /** 判定子项用的规则栈（深层在前，info/exclude 在最后）；不在仓库里时为 null */
        final Layer layers;
        /** 本目录是否被忽略（含「某个上级被忽略」） */
        final boolean ignored;
        /** 同上，但只看遍历根之下（遍历根本身及上级不算） */
        final boolean ignoredInWalk;
        /** 是否严格位于遍历根之下 */
        final boolean underWalk;

        DirInfo(String childPrefix, Layer layers, boolean ignored, boolean ignoredInWalk, boolean underWalk) {
            this.childPrefix = childPrefix;
            this.layers = layers;
            this.ignored = ignored;
            this.ignoredInWalk = ignoredInWalk;
            this.underWalk = underWalk;
        }
    }

    private static final DirInfo OUTSIDE = new DirInfo(null, null, false, false, false);

    private final class WalkMatcher implements Matcher {
        private final Path walkRoot;
        private final Set<String> alwaysVisibleDirs;
        private final Map<Path, DirInfo> dirs = new HashMap<>();

        WalkMatcher(Path walkRoot, Set<String> alwaysVisibleDirs) {
            this.walkRoot = walkRoot;
            this.alwaysVisibleDirs = alwaysVisibleDirs;
        }

        @Override
        public boolean isIgnored(Path path, boolean directory) {
            if (path == null) {
                return false;
            }
            Path abs = path.toAbsolutePath().normalize();
            if (directory) {
                DirInfo self = dir(abs);
                return self.underWalk ? self.ignoredInWalk : (!abs.equals(walkRoot) && self.ignored);
            }
            Path parent = abs.getParent();
            Path name = abs.getFileName();
            if (parent == null || name == null) {
                return false;
            }
            DirInfo p = dir(parent);
            boolean inWalk = p.underWalk || parent.equals(walkRoot);
            if (inWalk ? p.ignoredInWalk : p.ignored) {
                return true;
            }
            return matchSelf(p, name.toString(), false);
        }

        /** 只看路径自身（父目录的规则栈），不看父目录是否被忽略 */
        private boolean matchSelf(DirInfo parent, String name, boolean directory) {
            if (parent.layers == null) {
                return false;
            }
            if (directory && alwaysVisibleDirs.contains(name)) {
                return false;
            }
            String rel = parent.childPrefix.isEmpty() ? name : parent.childPrefix + name;
            for (Layer l = parent.layers; l != null; l = l.next) {
                Boolean hit = l.file.match(l.baseLen == 0 ? rel : rel.substring(l.baseLen), directory);
                if (hit != null) {
                    return hit;
                }
            }
            return false;
        }

        private DirInfo dir(Path dir) {
            DirInfo known = dirs.get(dir);
            if (known != null) {
                return known;
            }
            Path parentPath = dir.getParent();
            Path name = dir.getFileName();
            DirInfo parent = (parentPath == null || name == null) ? OUTSIDE : dir(parentPath);

            // 本目录自身是否被忽略：由父目录所在仓库的规则决定
            boolean self = name != null && matchSelf(parent, name.toString(), true);
            boolean underWalk = walkRoot != null && parentPath != null
                    && (parent.underWalk || parentPath.equals(walkRoot));
            boolean ignored = parent.ignored || self;
            boolean ignoredInWalk = underWalk && (self || (parent.underWalk && parent.ignoredInWalk));

            // 子项的规则栈：自带 .git 则从这里重新开始（嵌套仓库 / 子模块），否则叠加本层 .gitignore
            String childPrefix;
            Layer layers;
            Path dotGit = dir.resolve(".git");
            // File.exists 不抛异常（每个目录都要查一次，绝大多数不存在）
            if (dotGit.toFile().exists()) {
                childPrefix = "";
                Path exclude = excludeFileOf(dir, dotGit);
                GitIgnoreFile excludeFile = exclude == null ? GitIgnoreFile.EMPTY : load(exclude);
                layers = excludeFile.isEmpty() ? null : new Layer(excludeFile, 0, null);
                layers = push(dir, 0, layers);
                if (layers == null) {
                    layers = EMPTY_LAYER;
                }
            } else if (parent.layers != null) {
                childPrefix = parent.childPrefix + name + "/";
                layers = push(dir, childPrefix.length(), parent.layers);
            } else {
                childPrefix = null;
                layers = null;
            }

            DirInfo info = new DirInfo(childPrefix, layers, ignored, ignoredInWalk, underWalk);
            dirs.put(dir, info);
            return info;
        }

        /** 本目录有非空 .gitignore 时压一层 */
        private Layer push(Path dir, int baseLen, Layer below) {
            GitIgnoreFile file = load(dir.resolve(".gitignore"));
            return file.isEmpty() ? below : new Layer(file, baseLen, below);
        }
    }

    /** 在仓库内但没有任何规则：用空层占位，以区分「不在仓库里」（layers == null） */
    private static final Layer EMPTY_LAYER = new Layer(GitIgnoreFile.EMPTY, 0, null);
}
