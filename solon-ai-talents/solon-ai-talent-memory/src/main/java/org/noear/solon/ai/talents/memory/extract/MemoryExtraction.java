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
package org.noear.solon.ai.talents.memory.extract;

import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.talents.memory.MemoryManifestEntry;
import org.noear.solon.ai.talents.memory.MemoryScope;
import org.noear.solon.ai.talents.memory.MemoryStore;
import org.noear.solon.ai.talents.memory.i18n.MemoryI18n;
import org.noear.solon.ai.talents.memory.i18n.MemoryI18nKeys;
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 后台记忆提取的策略（参照 ZCode：提示词 + 工具沙箱）
 *
 * <ul>
 *   <li>{@link #buildPrompt}：只依据给定的新对话更新记忆，不调查、不核实；轮数有限，先并行读再并行写。</li>
 *   <li>{@link #checkCall}：只允许 {@link #TOOLS}，且路径落在已启用的记忆目录内。</li>
 * </ul>
 *
 * <p>调度见 {@link MemoryExtractionScheduler}，对话转写见 {@link MemoryTranscript}；执行（子代理）由宿主负责。</p>
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
public final class MemoryExtraction {
    /** 后台提取子代理可用的工具（读写都只限记忆目录） */
    public static final List<String> TOOLS = Collections.unmodifiableList(
            Arrays.asList("read", "glob", "grep", "ls", "write", "edit", "rm"));

    private final MemoryStore store;

    public MemoryExtraction(MemoryStore store) {
        this.store = store;
    }

    /**
     * 后台提取时一次工具调用是否允许
     *
     * @return 允许时为 null；否则为返回给模型的拒绝说明
     */
    public @Nullable String checkCall(String toolName, @Nullable String path, Locale locale) {
        boolean ok = toolName != null && TOOLS.contains(toolName);
        if (ok) {
            MemoryScope scope = MemoryScope.of(path);
            ok = scope != null && store.hasScope(scope) && (path == null || !path.contains(".."));
        }
        if (ok) {
            return null;
        }
        StringBuilder dirs = new StringBuilder();
        for (MemoryScope s : store.getScopes()) {
            if (dirs.length() > 0) {
                dirs.append(", ");
            }
            dirs.append(s.getAlias()).append('/');
        }
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("tools", String.join(" / ", TOOLS));
        vars.put("dirs", dirs.toString());
        vars.put("tool", String.valueOf(toolName));
        vars.put("path", path == null ? "" : path);
        return MemoryI18n.fmt(locale, MemoryI18nKeys.MEMORY_EXTRACT_DENIED, vars);
    }

    /**
     * 后台提取子代理的提示词
     *
     * @param messages 要提取的对话（只含新消息）
     * @param locale   语言
     */
    public String buildPrompt(List<ChatMessage> messages, Locale locale) {
        StringBuilder dirs = new StringBuilder();
        StringBuilder manifest = new StringBuilder();
        for (MemoryScope scope : store.getScopes()) {
            if (dirs.length() > 0) {
                dirs.append(", ");
            }
            dirs.append('`').append(scope.getAlias()).append("/`");
            String list = formatManifest(store.scanManifest(scope));
            if (list.length() > 0) {
                if (manifest.length() > 0) {
                    manifest.append('\n');
                }
                manifest.append(list);
            }
        }
        String manifestBlock = manifest.length() == 0
                ? MemoryI18n.get(locale, MemoryI18nKeys.MEMORY_EXTRACT_MANIFEST_EMPTY)
                : MemoryI18n.fmt(locale, MemoryI18nKeys.MEMORY_EXTRACT_MANIFEST, "list", manifest.toString());

        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("count", MemoryTranscript.countVisible(messages));
        vars.put("dirs", dirs.toString());
        vars.put("manifest", manifestBlock);
        vars.put("transcript", MemoryTranscript.render(messages, MemoryTranscript.DEFAULT_MAX_CHARS).trim());
        return MemoryI18n.fmt(locale, MemoryI18nKeys.MEMORY_EXTRACT_PROMPT, vars);
    }

    /**
     * 渲染清单（每行：{@code - [type] @workspace-memory/x.md (2026-12-08T10:00:00Z): description}）
     */
    public static String formatManifest(List<MemoryManifestEntry> manifest) {
        StringBuilder sb = new StringBuilder();
        for (MemoryManifestEntry e : manifest) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append("- ");
            if (e.getType() != null) {
                sb.append('[').append(e.getType()).append("] ");
            }
            sb.append(e.getLogicalPath());
            if (e.getLastModified() != null) {
                sb.append(" (").append(e.getLastModified().toString()).append(')');
            }
            if (e.getDescription() != null && !e.getDescription().isEmpty()) {
                sb.append(": ").append(e.getDescription());
            }
        }
        return sb.toString();
    }
}
