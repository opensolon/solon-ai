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

import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.SystemMessage;
import org.noear.solon.ai.chat.message.UserMessage;
import org.noear.solon.ai.harness.extension.memory.i18n.MemoryI18n;
import org.noear.solon.ai.harness.extension.memory.i18n.MemoryI18nKeys;
import org.noear.solon.lang.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 后台记忆提取的策略（参照 ZCode：提示词 + 工具沙箱 + 有效发言判定）
 *
 * <ul>
 *   <li>{@link #buildPrompt}：接在主会话上下文后面的那条指令——只依据「上面最近约 N 条」更新记忆，不调查、不核实；
 *   轮数有限，先并行读再并行写。</li>
 *   <li>{@link #checkCall}：只允许 {@link #TOOLS}，且路径落在已启用的记忆目录内。</li>
 *   <li>{@link #hasUserProse} / {@link #countVisible}：调度用的发言判定与计数（宿主注入的用户消息不算）。</li>
 * </ul>
 *
 * <p>调度见 {@link MemoryExtractionScheduler}；执行见 {@link MemoryExtractor}。</p>
 *
 * @author noear
 * @since 4.3.0
 */
final class MemoryExtraction {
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
     * 接在主会话上下文后面的提取指令
     *
     * @param messageCount 尚未处理的新消息数（「上面最近约 N 条」）
     * @param locale       语言
     */
    public String buildPrompt(int messageCount, Locale locale) {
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
        vars.put("count", Math.max(1, messageCount));
        vars.put("dirs", dirs.toString());
        vars.put("manifest", manifestBlock);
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

    // ---- 有效发言与计数（调度用） ----

    /** 有效用户发言的最少「词」数（中日韩文字按字计，拉丁文字按词计） */
    static final int MIN_USER_WORDS = 4;

    /** 是否为宿主注入的用户消息（带 {@code source} 元数据，如项目规范、记忆索引、任务通知；不是用户本人说的） */
    static boolean isInjected(ChatMessage m) {
        return m instanceof UserMessage && m.hasMetadata("source");
    }

    /** 对话消息数（系统消息与注入消息不计） */
    static int countVisible(List<ChatMessage> messages) {
        int n = 0;
        for (ChatMessage m : messages) {
            if (!(m instanceof SystemMessage) && !isInjected(m)) {
                n++;
            }
        }
        return n;
    }

    /** 是否含有值得提取的用户发言（至少一条非注入的用户消息达到 {@link #MIN_USER_WORDS} 个词） */
    static boolean hasUserProse(List<ChatMessage> messages) {
        for (ChatMessage m : messages) {
            if (m instanceof UserMessage && !isInjected(m) && wordCount(m.getContent()) >= MIN_USER_WORDS) {
                return true;
            }
        }
        return false;
    }

    static int wordCount(String text) {
        if (text == null) {
            return 0;
        }
        int n = 0;
        boolean inWord = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isIdeographic(c) || isKana(c) || isHangul(c)) {
                n++;
                inWord = false;
            } else if (Character.isLetterOrDigit(c)) {
                if (!inWord) {
                    n++;
                    inWord = true;
                }
            } else {
                inWord = false;
            }
        }
        return n;
    }

    private static boolean isKana(char c) {
        return (c >= '\u3040' && c <= '\u30FF');
    }

    private static boolean isHangul(char c) {
        return (c >= '\uAC00' && c <= '\uD7AF');
    }
}
