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
package org.noear.solon.ai.chat.message;

import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.chat.ChatConfigReadonly;
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;

import java.io.Serializable;
import java.util.Locale;
import java.util.Objects;

/**
 * 助手消息的产生者（发出请求时的提供者、接口地址与模型）。
 *
 * <p>签名、加密推理、服务端工具块等协议状态只对产生它的服务有效。目标方言据此判断能否回放：
 * 同一模型才回放与模型绑定的数据（签名、加密推理），同一端点才回放与服务绑定的数据（服务端工具块、容器）。
 * 产生者未知（旧数据）时按原有规则处理。</p>
 *
 * <p>接口地址只保留主机与路径（去掉协议头、用户信息、查询参数与片段），避免把密钥类参数写进会话。</p>
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
public final class MessageOrigin implements Serializable {
    private static final long serialVersionUID = 1L;

    /**
     * 产生者与目标的关系
     */
    public enum Match {
        /** 产生者未知（旧数据或目标配置缺失） */
        UNKNOWN,
        /** 同一提供者、同一端点、同一模型 */
        SAME_MODEL,
        /** 同一提供者、同一端点，模型不同 */
        SAME_ENDPOINT,
        /** 不同提供者或不同端点 */
        FOREIGN
    }

    private String provider;
    private String endpoint;
    private String model;

    public MessageOrigin() {
        //用于序列化
    }

    private MessageOrigin(String provider, String endpoint, String model) {
        this.provider = provider;
        this.endpoint = endpoint;
        this.model = model;
    }

    /**
     * 构建产生者
     *
     * @param provider 提供者
     * @param apiUrl   接口地址
     * @param model    模型
     */
    public static MessageOrigin of(@Nullable String provider, @Nullable String apiUrl, @Nullable String model) {
        return new MessageOrigin(lower(provider), normalizeEndpoint(apiUrl), lower(model));
    }

    /**
     * 从配置构建产生者；未配置模型时无法判断，返回 null（视为未知）
     */
    public static @Nullable MessageOrigin of(@Nullable ChatConfig config) {
        if (config == null || isBlank(config.getModel())) {
            return null;
        }
        return of(config.getProvider(), config.getApiUrl(), config.getModel());
    }

    /**
     * 从配置构建产生者；未配置模型时无法判断，返回 null（视为未知）
     */
    public static @Nullable MessageOrigin of(@Nullable ChatConfigReadonly config) {
        if (config == null || isBlank(config.getModel())) {
            return null;
        }
        return of(config.getProvider(), config.getApiUrl(), config.getModel());
    }

    /**
     * 判断消息产生者与目标的关系
     *
     * @param source 消息产生者（可为空）
     * @param target 目标配置（可为空）
     */
    public static Match match(@Nullable MessageOrigin source, @Nullable ChatConfig target) {
        if (source == null || target == null) {
            return Match.UNKNOWN;
        }
        return source.matchWith(of(target));
    }

    /**
     * 判断与目标的关系
     */
    public Match matchWith(@Nullable MessageOrigin target) {
        if (target == null) {
            return Match.UNKNOWN;
        }
        if (Objects.equals(nonNull(provider), nonNull(target.provider)) == false
                || Objects.equals(nonNull(endpoint), nonNull(target.endpoint)) == false) {
            return Match.FOREIGN;
        }
        return Objects.equals(nonNull(model), nonNull(target.model)) ? Match.SAME_MODEL : Match.SAME_ENDPOINT;
    }

    public String getProvider() {
        return provider;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public String getModel() {
        return model;
    }

    /**
     * 只保留主机与路径（小写主机；去掉协议头、用户信息、查询参数、片段与末尾斜杠）
     */
    static String normalizeEndpoint(@Nullable String apiUrl) {
        if (apiUrl == null) {
            return null;
        }
        String s = apiUrl.trim();
        int cut = indexOfAny(s, '?', '#');
        if (cut >= 0) {
            s = s.substring(0, cut);
        }
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        }
        int slash = s.indexOf('/');
        String host = slash < 0 ? s : s.substring(0, slash);
        String path = slash < 0 ? "" : s.substring(slash);
        int at = host.lastIndexOf('@');
        if (at >= 0) {
            host = host.substring(at + 1);
        }
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return host.toLowerCase(Locale.ROOT) + path;
    }

    private static int indexOfAny(String s, char a, char b) {
        int i = s.indexOf(a);
        int j = s.indexOf(b);
        if (i < 0) {
            return j;
        }
        if (j < 0) {
            return i;
        }
        return Math.min(i, j);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String lower(String s) {
        return s == null ? null : s.trim().toLowerCase(Locale.ROOT);
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof MessageOrigin)) return false;
        MessageOrigin that = (MessageOrigin) o;
        return Objects.equals(provider, that.provider)
                && Objects.equals(endpoint, that.endpoint)
                && Objects.equals(model, that.model);
    }

    @Override
    public int hashCode() {
        return Objects.hash(provider, endpoint, model);
    }

    @Override
    public String toString() {
        return "MessageOrigin{provider=" + provider + ", endpoint=" + endpoint + ", model=" + model + "}";
    }
}
