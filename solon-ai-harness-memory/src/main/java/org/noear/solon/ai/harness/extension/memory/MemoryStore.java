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
package org.noear.solon.ai.harness.extension.memory;

import org.noear.solon.ai.mount.source.FindOptions;
import org.noear.solon.ai.mount.source.MountEntry;
import org.noear.solon.ai.mount.source.MountSource;
import org.noear.solon.ai.mount.source.VirtualMountSource;
import org.noear.solon.ai.util.Markdown;
import org.noear.solon.ai.util.MarkdownUtil;
import org.noear.solon.lang.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 记忆存储（各作用域的挂载来源）：读取 {@code MEMORY.md} 索引、扫描记忆文件清单、对账索引与文件
 *
 * <p>来源一律包成 {@link VirtualMountSource}：本地目录与 db 等来源走同一条虚拟路径，且不进 shell 白名单。
 * 只读不写：记忆由模型用通用文件工具维护。</p>
 *
 * @author noear
 * @since 4.3.0
 */
class MemoryStore {
    private static final Logger LOG = LoggerFactory.getLogger(MemoryStore.class);

    /** 索引文件名 */
    public static final String INDEX_FILE = "MEMORY.md";
    /** 缺省 description 截断长度 */
    public static final int DESCRIPTION_MAX = 150;

    /** 清单最多列出的文件数 */
    static final int MANIFEST_LIMIT = 200;
    /** 清单每个文件最多读的行数（只为取 frontmatter） */
    static final int MANIFEST_HEAD_LINES = 30;
    /** 对账时最多列出的「不在索引里」的文件数 */
    static final int ORPHAN_LIST_LIMIT = 20;

    /** 索引行里的 markdown 链接目标：{@code [标题](文件.md)} */
    private static final Pattern LINK = Pattern.compile("\\]\\(\\s*<?([^)\\s>]+)>?(?:\\s+\"[^\"]*\")?\\s*\\)");

    private final Map<MemoryScope, MountSource> sources = new EnumMap<>(MemoryScope.class);
    private final Map<MemoryScope, Integer> maxLines = new EnumMap<>(MemoryScope.class);
    private final Map<MemoryScope, Integer> maxChars = new EnumMap<>(MemoryScope.class);

    /**
     * @param workspace 本工作区（项目）记忆来源；为 null 时不启用
     * @param user      跨项目的用户记忆来源；为 null 时不启用
     */
    public MemoryStore(@Nullable MountSource workspace, @Nullable MountSource user) {
        if (user != null) {
            sources.put(MemoryScope.USER, VirtualMountSource.of(user));
        }
        if (workspace != null) {
            sources.put(MemoryScope.WORKSPACE, VirtualMountSource.of(workspace));
        }
        for (MemoryScope s : MemoryScope.values()) {
            maxLines.put(s, s.getDefaultMaxLines());
            maxChars.put(s, s.getDefaultMaxChars());
        }
    }

    /**
     * 设置某个作用域索引的加载上限（超出截断并附提示）
     *
     * @param maxLines 最多行数（至少 1）
     * @param maxChars 最多字符数（至少 200）
     */
    public MemoryStore indexLimit(MemoryScope scope, int maxLines, int maxChars) {
        this.maxLines.put(scope, Math.max(1, maxLines));
        this.maxChars.put(scope, Math.max(200, maxChars));
        return this;
    }

    /** 索引加载上限：行数 */
    public int getIndexMaxLines(MemoryScope scope) {
        return maxLines.get(scope);
    }

    /** 索引加载上限：字符数 */
    public int getIndexMaxChars(MemoryScope scope) {
        return maxChars.get(scope);
    }

    /** 是否启用了该作用域 */
    public boolean hasScope(MemoryScope scope) {
        return sources.containsKey(scope);
    }

    /** 已启用的作用域（按 USER、WORKSPACE 顺序） */
    public List<MemoryScope> getScopes() {
        return new ArrayList<>(sources.keySet());
    }

    /** 是否一个作用域都没有启用 */
    public boolean isEmpty() {
        return sources.isEmpty();
    }

    /** 作用域的来源（已包成纯虚拟视图）；未启用时为 null */
    public @Nullable MountSource getSource(MemoryScope scope) {
        return sources.get(scope);
    }

    // ---------------- 索引 ----------------

    /**
     * 读取作用域的索引，并与实际的记忆文件对账（读取失败或未启用的作用域返回空索引）
     */
    public MemoryIndex loadIndex(MemoryScope scope) {
        int lines = getIndexMaxLines(scope);
        int chars = getIndexMaxChars(scope);
        MountSource source = sources.get(scope);
        if (source == null) {
            return MemoryIndex.empty(scope, lines, chars);
        }

        String raw;
        try {
            raw = source.readStringOrNull(INDEX_FILE);
        } catch (IOException | RuntimeException e) {
            LOG.warn("Memory index read failed: {}/{}: {}", scope.getAlias(), INDEX_FILE, e.getMessage());
            raw = null;
        }
        List<MountEntry> files = listMemoryFiles(source, scope);
        if (raw == null && files.isEmpty()) {
            return MemoryIndex.empty(scope, lines, chars);
        }

        String full = raw == null ? "" : stripTopLevelHtmlComments(parse(raw, false).getContent()).trim();

        // ---- 截断 ----
        String text = full;
        boolean truncated = false;
        String[] all = text.isEmpty() ? new String[0] : text.split("\n", -1);
        if (all.length > lines) {
            text = String.join("\n", Arrays.asList(all).subList(0, lines));
            truncated = true;
        }
        if (text.length() > chars) {
            int nl = text.lastIndexOf('\n', chars);
            text = text.substring(0, nl > 0 ? nl : chars);
            truncated = true;
        }

        // ---- 对账（按完整索引，不受截断影响）；按路径排序：只改正文不影响版本与提示 ----
        files = new ArrayList<>(files);
        files.sort(Comparator.comparing(MountEntry::getPath));
        Set<String> linked = linksOf(full, scope);
        Set<String> present = new LinkedHashSet<>();
        List<MountEntry> orphanFiles = new ArrayList<>();
        StringBuilder fingerprint = new StringBuilder(raw == null ? "" : raw);
        for (MountEntry e : files) {
            present.add(e.getPath());
            fingerprint.append('\u0000').append(e.getPath());
            if (!linked.contains(e.getPath())) {
                orphanFiles.add(e);
            }
        }
        List<String> missing = new ArrayList<>();
        for (String link : linked) {
            if (!present.contains(link)) {
                missing.add(link);
            }
        }

        List<MemoryManifestEntry> orphans = new ArrayList<>();
        for (MountEntry e : orphanFiles) {
            if (orphans.size() >= ORPHAN_LIST_LIMIT) {
                break;
            }
            orphans.add(entryOf(source, scope, e));
        }

        return new MemoryIndex(scope, text, digest(fingerprint.toString()), truncated, lines, chars,
                orphans, orphanFiles.size(), missing);
    }

    /**
     * 索引里链接到的本作用域文件（来源内路径）：只认相对路径的 {@code .md}，去掉 {@code ./}、锚点与本作用域别名前缀；
     * 外部链接、其它作用域的链接不算
     */
    static Set<String> linksOf(String index, MemoryScope scope) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = LINK.matcher(index);
        while (m.find()) {
            String target = m.group(1).trim();
            int hash = target.indexOf('#');
            if (hash >= 0) {
                target = target.substring(0, hash);
            }
            if (target.startsWith(scope.getAlias() + "/")) {
                target = target.substring(scope.getAlias().length() + 1);
            }
            while (target.startsWith("./")) {
                target = target.substring(2);
            }
            if (target.isEmpty() || target.startsWith("@") || target.startsWith("/") || target.contains(":")
                    || target.contains("..") || !target.endsWith(".md") || INDEX_FILE.equals(target)) {
                continue;
            }
            out.add(target);
        }
        return out;
    }

    /**
     * 按对账结果增量修复索引：给没写进索引的记忆文件各补一行 {@code - [name](path) — description}（按路径排序追加在末尾），
     * 去掉只链接到已不存在文件的行；其余内容（模型写的标题、钩子、顺序、分组与注释）原样保留。
     *
     * <p>不整份重生成：索引由模型维护，重生成会冲掉它的措辞与组织。超出上限的精简不在这里做（交给模型整理）。</p>
     *
     * @return 是否改动了索引（未启用的作用域返回 false）
     */
    public boolean syncIndex(MemoryScope scope) throws IOException {
        MountSource source = sources.get(scope);
        if (source == null) {
            return false;
        }
        String raw = source.readStringOrNull(INDEX_FILE);
        List<MountEntry> files = new ArrayList<>(listMemoryFiles(source, scope));
        files.sort(Comparator.comparing(MountEntry::getPath));
        Set<String> present = new LinkedHashSet<>();
        for (MountEntry e : files) {
            present.add(e.getPath());
        }

        boolean changed = false;
        List<String> out = new ArrayList<>();
        boolean fence = false;
        String text = raw == null ? "" : raw.replace("\r\n", "\n");
        for (String line : text.isEmpty() ? new String[0] : text.split("\n", -1)) {
            String t = line.trim();
            if (t.startsWith("```") || t.startsWith("~~~")) {
                fence = !fence;
            }
            if (!fence) {
                Set<String> links = linksOf(line, scope);
                if (!links.isEmpty() && Collections.disjoint(links, present)) {
                    changed = true; // 只指向已不存在的文件
                    continue;
                }
            }
            out.add(line);
        }
        while (!out.isEmpty() && out.get(out.size() - 1).trim().isEmpty()) {
            out.remove(out.size() - 1);
        }

        Set<String> linked = linksOf(String.join("\n", out), scope);
        for (MountEntry e : files) {
            if (!linked.contains(e.getPath())) {
                out.add(indexLineOf(entryOf(source, scope, e)));
                changed = true;
            }
        }

        if (changed) {
            source.writeString(INDEX_FILE, out.isEmpty() ? "" : String.join("\n", out) + "\n");
        }
        return changed;
    }

    /** 一条索引行：{@code - [name](path) — description}（与规则里要求模型写的格式一致） */
    static String indexLineOf(MemoryManifestEntry e) {
        String title = e.getName().replace('[', ' ').replace(']', ' ').trim();
        String desc = e.getDescription() == null ? "" : e.getDescription().trim();
        return "- [" + (title.isEmpty() ? e.getPath() : title) + "](" + e.getPath() + ")" + (desc.isEmpty() ? "" : " — " + desc);
    }

    // ---------------- 清单 ----------------

    /**
     * 扫描作用域内的记忆文件清单（只读头部 frontmatter；跳过 {@code MEMORY.md}、隐藏文件与空文件；按修改时间倒序，最多 200 个）
     */
    public List<MemoryManifestEntry> scanManifest(MemoryScope scope) {
        MountSource source = sources.get(scope);
        if (source == null) {
            return Collections.emptyList();
        }
        List<MountEntry> files = listMemoryFiles(source, scope);
        if (files.size() > MANIFEST_LIMIT) {
            files = files.subList(0, MANIFEST_LIMIT);
        }

        List<MemoryManifestEntry> out = new ArrayList<>();
        for (MountEntry e : files) {
            out.add(entryOf(source, scope, e));
        }
        return out;
    }

    /** 记忆文件（不含索引、隐藏文件与空文件），按修改时间倒序 */
    private static List<MountEntry> listMemoryFiles(MountSource source, MemoryScope scope) {
        List<MountEntry> entries;
        try {
            entries = source.find("", FindOptions.builder().filesOnly(true).build());
        } catch (IOException | RuntimeException e) {
            LOG.warn("Memory scan failed: {}: {}", scope.getAlias(), e.getMessage());
            return Collections.emptyList();
        }

        List<MountEntry> files = new ArrayList<>();
        for (MountEntry e : entries) {
            if (e.isDirectory() || !e.getName().endsWith(".md") || INDEX_FILE.equals(e.getPath())
                    || isHiddenPath(e.getPath()) || e.getSize() == 0) {
                continue;
            }
            files.add(e);
        }
        files.sort(Comparator.comparingLong((MountEntry e) -> e.getLastModified() == null ? 0 : e.getLastModified().toEpochMilli())
                .reversed()
                .thenComparing(MountEntry::getPath));
        return files;
    }

    private static MemoryManifestEntry entryOf(MountSource source, MemoryScope scope, MountEntry e) {
        Markdown md = parse(readHead(source, e.getPath()), false);
        String base = e.getName().substring(0, e.getName().length() - 3);
        String name = notBlank(md.getName()) ? md.getName().trim() : base;
        String desc = notBlank(md.getDescription()) ? oneLine(md.getDescription()) : firstLine(md.getContent(), DESCRIPTION_MAX);
        return new MemoryManifestEntry(scope, e.getPath(), name, desc, typeOf(md), e.getLastModified());
    }

    // ---------------- 工具方法 ----------------

    /** 解析记忆文件（frontmatter 由 {@link MarkdownUtil} 按 YAML 解析；不是合法 YAML 时元数据为空，正文照常） */
    public static Markdown parse(@Nullable String text, boolean onlyFrontmatter) {
        String s = text == null ? "" : text.replace("\r\n", "\n");
        if (s.startsWith("\uFEFF")) {
            s = s.substring(1);
        }
        return MarkdownUtil.resolve(Arrays.asList(s.split("\n", -1)), onlyFrontmatter);
    }

    /** 记忆类型：{@code metadata.type}，兼容顶层 {@code type}；缺失时为 null */
    public static @Nullable String typeOf(Markdown md) {
        String t = md.getMeta("metadata").get("type").getString();
        if (!notBlank(t)) {
            t = md.getMeta("type").getString();
        }
        return notBlank(t) ? t.trim() : null;
    }

    /** 正文首个非空行（去掉标题符号，截断到 max 个字符） */
    public static String firstLine(@Nullable String body, int max) {
        if (body != null) {
            for (String line : body.split("\n")) {
                String t = line.trim();
                while (t.startsWith("#")) {
                    t = t.substring(1).trim();
                }
                if (!t.isEmpty()) {
                    return t.length() > max ? t.substring(0, max) + "…" : t;
                }
            }
        }
        return "";
    }

    /** 去掉顶层（不在代码块里的）HTML 注释 */
    static String stripTopLevelHtmlComments(String text) {
        if (!text.contains("<!--")) {
            return text;
        }
        StringBuilder out = new StringBuilder();
        boolean fence = false;
        boolean comment = false;
        for (String line : text.split("\n", -1)) {
            String t = line.trim();
            if (!comment && (t.startsWith("```") || t.startsWith("~~~"))) {
                fence = !fence;
            }
            if (fence) {
                out.append(line).append('\n');
                continue;
            }
            StringBuilder kept = new StringBuilder();
            int i = 0;
            while (i < line.length()) {
                if (comment) {
                    int end = line.indexOf("-->", i);
                    if (end < 0) {
                        i = line.length();
                    } else {
                        comment = false;
                        i = end + 3;
                    }
                } else {
                    int start = line.indexOf("<!--", i);
                    if (start < 0) {
                        kept.append(line, i, line.length());
                        i = line.length();
                    } else {
                        kept.append(line, i, start);
                        comment = true;
                        i = start + 4;
                    }
                }
            }
            if (kept.toString().trim().isEmpty() && !line.trim().isEmpty()) {
                continue; // 整行都是注释：连行一起去掉
            }
            out.append(kept).append('\n');
        }
        return out.toString();
    }

    static String digest(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(text.hashCode()) + ":" + text.length();
        }
    }

    private static String oneLine(String s) {
        return s.replace('\r', ' ').replace('\n', ' ').trim();
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static boolean isHiddenPath(String path) {
        for (String seg : path.split("/")) {
            if (seg.startsWith(".")) {
                return true;
            }
        }
        return false;
    }

    private static String readHead(MountSource source, String path) {
        StringBuilder sb = new StringBuilder();
        try (InputStream in = source.openRead(path);
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            int n = 0;
            while (n < MANIFEST_HEAD_LINES && (line = reader.readLine()) != null) {
                sb.append(line).append('\n');
                n++;
            }
        } catch (IOException | RuntimeException e) {
            LOG.debug("Memory head read failed: {}: {}", path, e.getMessage());
        }
        return sb.toString();
    }
}
