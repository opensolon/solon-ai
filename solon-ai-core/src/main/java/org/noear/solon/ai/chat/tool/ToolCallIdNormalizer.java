/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.chat.tool;

import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具调用 id 规范化（每次构建请求新建一个，用完即弃）。
 *
 * <p>不同服务对调用 id 的要求不同（如 Anthropic 只收 {@code [A-Za-z0-9_-]}、最长 64 位；OpenAI 官方最长 40 位且必填），
 * 切换方言后历史里其他服务产生的 id 可能不合规，有的服务（如部分 Gemini、Ollama）还会不给 id。
 * 方言按请求顺序遍历：遇到一批调用先 {@link #beginCalls()}，每个调用用 {@link #call(String, String)} 取得要写出的 id，
 * 每个结果用 {@link #result(String)} 取得配对后的 id。</p>
 *
 * <p>为不打断提示词缓存：合规的 id 原样保留；需要改写或补齐时只依据 id 本身与调用内容生成，
 * 同一段历史每次得到同样的结果，追加新消息也不影响已有消息的 id。</p>
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
public final class ToolCallIdNormalizer {
    private final boolean restrictCharset;
    private final int maxLength;
    private final boolean required;

    private final Map<String, String> mapped = new HashMap<>();
    private final Map<String, Integer> seedCounts = new HashMap<>();
    private final List<Entry> pending = new ArrayList<>();

    /**
     * @param restrictCharset 是否只允许 {@code [A-Za-z0-9_-]}
     * @param maxLength       最大长度（不大于 0 表示不限）
     * @param required        缺失 id 时是否补齐
     */
    public ToolCallIdNormalizer(boolean restrictCharset, int maxLength, boolean required) {
        this.restrictCharset = restrictCharset;
        this.maxLength = maxLength;
        this.required = required;
    }

    /**
     * 开始一批新的调用（同一条助手消息里的调用为一批；之前未配对的调用不再参与配对）
     */
    public void beginCalls() {
        pending.clear();
    }

    /**
     * 取得要写出的调用 id
     *
     * @param id   原 id（可为空）
     * @param seed 补齐 id 时用的种子（应只由调用内容决定，如所在消息的 JSON 加序号）
     * @return 合规的 id；原 id 为空且不要求补齐时返回 null
     */
    public @Nullable String call(@Nullable String id, String seed) {
        if (id == null || id.isEmpty()) {
            String generated = required ? generate(seed) : null;
            pending.add(new Entry(null, generated));
            return generated;
        }

        String normalized = normalize(id);
        if (normalized.equals(id) == false) {
            mapped.put(id, normalized);
        }
        pending.add(new Entry(id, normalized));
        return normalized;
    }

    /**
     * 取得要写出的结果 id（与调用 id 配对）
     *
     * @param id 原结果 id（可为空）
     */
    public @Nullable String result(@Nullable String id) {
        boolean hasId = id != null && id.isEmpty() == false;

        if (hasId) {
            for (Entry entry : pending) {
                if (entry.used == false && id.equals(entry.originalId)) {
                    entry.used = true;
                    return entry.writtenId;
                }
            }
        }

        //原调用没有 id（补齐的），结果的 id 缺失或对不上（如 Gemini 用函数名兜底）：按顺序配给下一个未配对的调用
        for (Entry entry : pending) {
            if (entry.used == false && entry.originalId == null && entry.writtenId != null) {
                entry.used = true;
                return entry.writtenId;
            }
        }

        if (hasId) {
            String m = mapped.get(id);
            return m != null ? m : normalize(id);
        }

        return id;
    }

    /**
     * 合规的 id 原样返回；否则清洗非法字符、按长度截断，并追加原 id 的哈希（避免不同 id 清洗后撞名）
     */
    public String normalize(String id) {
        if (isCompliant(id)) {
            return id;
        }

        String cached = mapped.get(id);
        if (cached != null) {
            return cached;
        }

        StringBuilder buf = new StringBuilder(id.length());
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            buf.append(restrictCharset && isAllowed(c) == false ? '_' : c);
        }

        String suffix = "_" + sha256Hex(id).substring(0, 8);
        String prefix = buf.toString();
        if (maxLength > 0 && prefix.length() + suffix.length() > maxLength) {
            prefix = prefix.substring(0, Math.max(0, maxLength - suffix.length()));
        }
        return prefix + suffix;
    }

    /**
     * 是否合规（字符集与长度）
     */
    public boolean isCompliant(String id) {
        if (id == null || id.isEmpty()) {
            return false;
        }
        if (maxLength > 0 && id.length() > maxLength) {
            return false;
        }
        if (restrictCharset) {
            for (int i = 0; i < id.length(); i++) {
                if (isAllowed(id.charAt(i)) == false) {
                    return false;
                }
            }
        }
        return true;
    }

    private String generate(String seed) {
        String key = seed == null ? "" : seed;
        int n = seedCounts.merge(key, 1, Integer::sum);
        String id = "call_" + sha256Hex(key + "#" + n).substring(0, 16);
        if (maxLength > 0 && id.length() > maxLength) {
            id = id.substring(0, maxLength);
        }
        return id;
    }

    private static boolean isAllowed(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder buf = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                buf.append(Character.forDigit((b >>> 4) & 0x0f, 16));
                buf.append(Character.forDigit(b & 0x0f, 16));
            }
            return buf.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Unable to hash tool call id", e);
        }
    }

    private static final class Entry {
        final String originalId;
        final String writtenId;
        boolean used;

        Entry(String originalId, String writtenId) {
            this.originalId = originalId;
            this.writtenId = writtenId;
        }
    }
}
