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
package org.noear.solon.ai.talents.memory.legacy;

import org.noear.solon.ai.mount.source.FindOptions;
import org.noear.solon.ai.mount.source.MountEntry;
import org.noear.solon.ai.mount.source.MountSource;
import org.noear.solon.ai.mount.source.MoveOptions;
import org.noear.solon.ai.talents.memory.MemoryStore;
import org.noear.solon.ai.util.Markdown;
import org.noear.solon.ai.util.MarkdownUtil;
import org.noear.solon.lang.Preview;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 旧版记忆（4.2 及以前 {@code MemoryTalent} 的 Md 存储：{@code <userId>__<key>.md}，frontmatter 含 importance / ttl / stored_at）
 * 转为新格式（{@code <key>.md}，frontmatter：name / description / metadata.type）并生成 {@code MEMORY.md} 索引。
 *
 * <ul>
 *   <li>只迁 {@code shared__} 前缀（未开会话隔离时的写法）与无前缀的条目；其它前缀（会话隔离留下的）只备份、不迁。</li>
 *   <li>已过期的条目（{@code stored_at + ttl} 早于现在）只备份、不迁。</li>
 *   <li>原文件一律移到 {@code .legacy-<日期>/} 下；完成后写入 {@code .migrated} 标记。可重复执行：有标记即跳过，
 *   没有旧格式文件时什么都不做。</li>
 *   <li>同一位置的迁移串行执行：多个工作区同时打开时都会迁移同一个用户级目录。</li>
 * </ul>
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
public final class MemoryMigrator {
    private static final Logger LOG = LoggerFactory.getLogger(MemoryMigrator.class);

    /** 迁移完成标记 */
    public static final String MARKER = ".migrated";
    /** 未开会话隔离时旧版的 userId */
    static final String SHARED_PREFIX = "shared__";

    private static final DateTimeFormatter OLD_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 按来源位置串行（内存等没有位置的来源按对象本身） */
    private static final Map<String, Object> LOCKS = new ConcurrentHashMap<>();

    private MemoryMigrator() {
    }

    /**
     * 按需迁移
     *
     * @param source      作用域来源（迁移在来源根目录进行）
     * @param defaultType 迁入条目的 metadata.type（如项目层用 {@code project}、用户层用 {@code user}）
     * @return 迁入的条目数（未迁移时为 0）
     */
    public static int migrateIfNeeded(MountSource source, String defaultType) throws IOException {
        if (source == null) {
            return 0;
        }
        synchronized (lockOf(source)) {
            return migrateDo(source, defaultType);
        }
    }

    static Object lockOf(MountSource source) {
        String location = source.getLocation();
        if (location == null || location.isEmpty() || location.equals(source.getScheme())) {
            return source;
        }
        return LOCKS.computeIfAbsent(source.getScheme() + ":" + location, k -> new Object());
    }

    private static int migrateDo(MountSource source, String defaultType) throws IOException {
        if (source.exists(MARKER)) {
            return 0;
        }

        List<MountEntry> legacy = new ArrayList<>();
        for (MountEntry e : source.list("")) {
            if (!e.isDirectory() && e.getName().endsWith(".md") && !MemoryStore.INDEX_FILE.equals(e.getName())
                    && isLegacy(source, e.getPath())) {
                legacy.add(e);
            }
        }
        if (legacy.isEmpty()) {
            return 0;
        }

        String backupDir = ".legacy-" + LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        Set<String> used = new HashSet<>();
        for (MountEntry e : source.find("", FindOptions.builder().filesOnly(true).build())) {
            used.add(e.getPath());
        }

        Map<String, String> indexLines = new LinkedHashMap<>();
        int migrated = 0;
        for (MountEntry e : legacy) {
            String raw = source.readStringOrNull(e.getPath());
            Markdown md = MemoryStore.parse(raw, false);
            String storeKey = md.getName();
            if (storeKey == null || storeKey.isEmpty()) {
                storeKey = e.getName().substring(0, e.getName().length() - 3);
            }

            // 先备份原文件再写新文件：无前缀的旧文件与新文件可能同名
            source.move(e.getPath(), backupDir + "/" + e.getName(), MoveOptions.replaceExisting());
            used.remove(e.getPath());

            boolean shared = storeKey.startsWith(SHARED_PREFIX) || !storeKey.contains("__");
            String key = shared && storeKey.startsWith(SHARED_PREFIX) ? storeKey.substring(SHARED_PREFIX.length()) : storeKey;

            if (shared && !isExpired(md) && !key.trim().isEmpty()) {
                String body = md.getContent();
                String description = MemoryStore.firstLine(body, MemoryStore.DESCRIPTION_MAX);
                String file = uniqueFile(slug(key), used);

                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("name", key.trim());
                meta.put("description", description);
                Map<String, Object> nested = new LinkedHashMap<>();
                nested.put("type", defaultType);
                meta.put("metadata", nested);
                source.writeString(file, MarkdownUtil.toMarkdownWithMetadata(meta, body.trim() + "\n"));
                indexLines.put(file, "- [" + key.trim() + "](" + file + ") — " + description);
                migrated++;
            }
        }

        if (!indexLines.isEmpty()) {
            String old = source.readStringOrNull(MemoryStore.INDEX_FILE);
            StringBuilder index = new StringBuilder(old == null ? "" : old.trim());
            for (String line : indexLines.values()) {
                if (index.length() > 0) {
                    index.append('\n');
                }
                index.append(line);
            }
            source.writeString(MemoryStore.INDEX_FILE, index.append('\n').toString());
        }
        source.writeString(MARKER, "migrated " + LocalDateTime.now().format(OLD_TIME) + ": " + migrated + " of " + legacy.size() + "\n");
        LOG.info("Memory migrated: {} of {} legacy entries (backup: {})", migrated, legacy.size(), backupDir);
        return migrated;
    }

    /** 旧格式：frontmatter 带 stored_at 或 ttl */
    private static boolean isLegacy(MountSource source, String path) {
        try {
            Markdown md = MemoryStore.parse(source.readStringOrNull(path), true);
            return md.hasMeta("stored_at") || md.hasMeta("ttl");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static boolean isExpired(Markdown md) {
        int ttl = md.getMeta("ttl").getInt(-1);
        String stored = md.getMeta("stored_at").getString();
        if (ttl <= 0 || stored == null || stored.isEmpty()) {
            return false;
        }
        try {
            LocalDateTime at = LocalDateTime.parse(stored, OLD_TIME);
            return Duration.between(at, LocalDateTime.now()).getSeconds() > ttl;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 文件名：保留字母、数字（含中日韩文字）、点、下划线与短横线，其余换成短横线 */
    static String slug(String key) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.') {
                sb.append(c);
            } else if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '-') {
                sb.append('-');
            }
        }
        String s = sb.toString();
        while (s.startsWith(".") || s.startsWith("-")) {
            s = s.substring(1);
        }
        while (s.endsWith("-") || s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.length() > 80) {
            s = s.substring(0, 80);
        }
        return s.isEmpty() ? "memory" : s;
    }

    private static String uniqueFile(String base, Set<String> used) {
        String file = base + ".md";
        int n = 2;
        while (used.contains(file) || MemoryStore.INDEX_FILE.equals(file)) {
            file = base + "-" + n++ + ".md";
        }
        used.add(file);
        return file;
    }
}
