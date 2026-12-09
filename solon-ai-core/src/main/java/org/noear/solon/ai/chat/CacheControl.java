/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.chat;

import org.noear.solon.lang.NonNull;
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/**
 * LLM Prompt Caching 缓存控制
 *
 * <p>支持两种缓存模式：
 * <ul>
 *   <li><b>Anthropic 风格</b>：通过 {@code cache_control: { type: "ephemeral" }} 标记消息断点，
 *       让 LLM 提供商缓存该断点之前的所有内容（系统提示词 + 工具定义 + 历史消息）</li>
 *   <li><b>OpenAI 风格</b>：通过 {@code prompt_cache_key} 在请求中指定缓存键，
 *       LLM 提供商自动缓存并复用相同键的前缀上下文</li>
 * </ul>
 *
 * <p>注意：OpenAI 的 Prompt Caching 是全自动的（基于前缀哈希自动命中），无需额外配置。
 *
 * <p>使用示例：
 * <pre>{@code
 * // Anthropic：设置 ephemeral 缓存断点（缓存系统提示词 + 工具定义）
 * o.cacheControl(CacheControl.ofEphemeral());
 *
 * // Anthropic：使用 1 小时 TTL（跨较长间隔的会话保持缓存存活）
 * o.cacheControl(CacheControl.ofEphemeral("1h"));
 *
 * // DeepSeek：设置 prompt_cache_key 缓存键
 * o.cacheControl(CacheControl.ofPromptKey("session:abc123:v1"));
 *
 * // 按会话区分缓存键：{session} 替换为会话标识的摘要（OpenAI 官方端点未配置缓存键时缺省即按会话）
 * o.cacheControl(CacheControl.ofPromptKey("myapp:{session}"));
 * }</pre>
 *
 * @author noear
 * @since 4.0
 */
@Preview("4.0")
public class CacheControl {
    /**
     * 缓存键里的会话占位：发请求时替换为会话标识的摘要，每个会话用自己的缓存键
     * （一个键上的请求过多时服务端会分流，命中率反而下降）
     *
     * @since 4.3.0
     */
    public static final String SESSION_PLACEHOLDER = "{session}";

    /**
     * 工具上下文里的缓存亲和标识（优先于会话标识）：子代理设为父会话的，与父会话共用缓存键
     *
     * @since 4.3.0
     */
    public static final String ATTR_CACHE_AFFINITY = "__cacheAffinity";

    // 缓存控制（Anthropic 风格）
    private String type;

    // 缓存存活时长（Anthropic 风格，如 "5m" / "1h"；为空则用供应商默认值 5m）
    private String ttl;

    // 缓存键（OpenAI 风格）
    private String promptCacheKey;

    public CacheControl() {
        // 用于反序列化
    }

    private CacheControl(String type, String ttl, String promptCacheKey) {
        this.type = type;
        this.ttl = ttl;
        this.promptCacheKey = promptCacheKey;
    }

    /**
     * Anthropic 风格：创建 ephemeral 缓存控制
     * <p>在系统提示词和工具定义末尾添加 cache_control 断点，缓存前缀上下文</p>
     */
    public static CacheControl ofEphemeral() {
        return new CacheControl("ephemeral", null, null);
    }

    /**
     * Anthropic 风格：创建带 TTL 的 ephemeral 缓存控制
     *
     * @param ttl 缓存存活时长，如 "5m"（默认）或 "1h"
     * @since 4.0.4
     */
    public static CacheControl ofEphemeral(String ttl) {
        return new CacheControl("ephemeral", ttl, null);
    }

    public static CacheControl ofType(String type) {
        return new CacheControl(type, null, null);
    }

    /**
     * Anthropic 风格：创建带 TTL 的指定类型缓存控制
     *
     * @param type 缓存类型（如 "ephemeral"）
     * @param ttl  缓存存活时长，如 "5m"（默认）或 "1h"
     * @since 4.0.4
     */
    public static CacheControl ofType(String type, String ttl) {
        return new CacheControl(type, ttl, null);
    }

    /**
     * DeepSeek 风格：通过 prompt_cache_key 指定缓存键
     *
     * @param promptCacheKey 缓存键，相同键的请求将复用缓存的前缀上下文
     */
    public static CacheControl ofPromptKey(String promptCacheKey) {
        return new CacheControl(null, null, promptCacheKey);
    }

    /**
     * 获取缓存类型（Anthropic 风格，如 "ephemeral"）
     */
    public String getType() {
        return type;
    }

    /**
     * 获取缓存存活时长（Anthropic 风格，如 "5m" / "1h"；为空表示用供应商默认值）
     *
     * @since 4.0.4
     */
    public @NonNull String getTtl() {
        if (ttl == null) {
            return "5m";
        } else {
            return ttl;
        }
    }

    /**
     * 获取缓存键（DeepSeek 风格）
     */
    public String getPromptCacheKey() {
        return promptCacheKey;
    }

    /**
     * 解析本次请求的 {@code prompt_cache_key}（供方言调用）。
     *
     * <ul>
     *     <li>配置了缓存键：其中的 {@link #SESSION_PLACEHOLDER} 替换为会话摘要，其余原样；</li>
     *     <li>没有配置、且 {@code defaultBySession} 为 true：用会话摘要作缓存键（每个会话一个键）；</li>
     *     <li>其余返回 null（不发送）。</li>
     * </ul>
     *
     * <p>会话取工具上下文里的 {@link #ATTR_CACHE_AFFINITY}，没有时取 {@code ChatSession.ATTR_SESSIONID}；
     * 只发摘要，不暴露原始标识。</p>
     *
     * @param cacheControl     缓存控制（可为空）
     * @param toolContext      工具上下文（可为空）
     * @param defaultBySession 没有配置缓存键时是否按会话生成
     * @since 4.3.0
     */
    public static @Nullable String resolvePromptCacheKey(@Nullable CacheControl cacheControl,
                                                         @Nullable Map<String, Object> toolContext,
                                                         boolean defaultBySession) {
        String configured = cacheControl == null ? null : cacheControl.getPromptCacheKey();
        String affinity = affinityOf(toolContext);

        if (configured != null && configured.isEmpty() == false) {
            if (affinity == null || configured.contains(SESSION_PLACEHOLDER) == false) {
                return configured;
            }
            return configured.replace(SESSION_PLACEHOLDER, digest(affinity));
        }

        if (defaultBySession && affinity != null) {
            return digest(affinity);
        }

        return null;
    }

    private static @Nullable String affinityOf(@Nullable Map<String, Object> toolContext) {
        if (toolContext == null) {
            return null;
        }
        Object value = toolContext.get(ATTR_CACHE_AFFINITY);
        if (value == null || String.valueOf(value).isEmpty()) {
            value = toolContext.get(ChatSession.ATTR_SESSIONID);
        }
        return value == null || String.valueOf(value).isEmpty() ? null : String.valueOf(value);
    }

    private static String digest(String text) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder buf = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                buf.append(Character.forDigit((bytes[i] >>> 4) & 0x0f, 16));
                buf.append(Character.forDigit(bytes[i] & 0x0f, 16));
            }
            return buf.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Unable to digest session id", e);
        }
    }
}