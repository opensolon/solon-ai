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
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 按产生者筛选协议回放状态（供方言在构建请求前调用）。
 *
 * <p>签名、加密推理等只对产生它的模型有效，服务端工具块、容器等只对产生它的端点有效；
 * 换了模型或端点后原样回放，服务端会拒绝或返回空响应。本工具在构建请求前把历史里不能回放的键去掉：</p>
 * <ul>
 *     <li>同一模型、或产生者未知（旧数据）：原样保留，请求字节不变；</li>
 *     <li>同一端点、不同模型：只保留端点级的键；</li>
 *     <li>不同端点：去掉全部键（保留空状态，避免方言转而读取旧字段）。</li>
 * </ul>
 *
 * <p>只复制需要改动的消息，传入的列表与消息都不修改；结果只由消息内容与目标配置决定，
 * 同一段历史每次得到同样的请求，不打断前缀缓存。</p>
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
public final class ProtocolStateReplay {
    private ProtocolStateReplay() {
    }

    /**
     * 筛选历史消息里指定协议的回放状态
     *
     * @param messages           历史消息
     * @param target             目标配置
     * @param protocol           协议标识
     * @param endpointScopedKeys 端点级的键（同一端点不同模型时保留）；其余键一律视为模型级
     * @return 无需改动时返回原列表
     */
    public static List<ChatMessage> filter(@Nullable List<ChatMessage> messages,
                                           @Nullable ChatConfig target,
                                           String protocol,
                                           @Nullable Collection<String> endpointScopedKeys) {
        if (messages == null || messages.isEmpty() || target == null || protocol == null) {
            return messages;
        }

        Set<String> endpointKeys = endpointScopedKeys == null
                ? Collections.<String>emptySet() : new HashSet<>(endpointScopedKeys);
        MessageOrigin targetOrigin = MessageOrigin.of(target);
        List<ChatMessage> out = null;

        for (int i = 0; i < messages.size(); i++) {
            ChatMessage message = messages.get(i);
            ChatMessage adapted = adapt(message, targetOrigin, protocol, endpointKeys);

            if (adapted != message && out == null) {
                out = new ArrayList<>(messages.size());
                out.addAll(messages.subList(0, i));
            }

            if (out != null) {
                out.add(adapted);
            }
        }

        return out == null ? messages : out;
    }

    private static ChatMessage adapt(ChatMessage message, MessageOrigin targetOrigin,
                                     String protocol, Set<String> endpointKeys) {
        if (!(message instanceof AssistantMessage)) {
            return message;
        }

        AssistantMessage assistant = (AssistantMessage) message;
        MessageOrigin origin = assistant.getOrigin();
        if (origin == null) {
            return message; //旧数据：按原有规则处理
        }

        MessageOrigin.Match match = origin.matchWith(targetOrigin);
        if (match == MessageOrigin.Match.SAME_MODEL || match == MessageOrigin.Match.UNKNOWN) {
            return message;
        }

        MessageProtocolState state = assistant.getProtocolState(protocol);
        if (state == null) {
            return message;
        }

        Map<String, Object> data = state.getData();
        if (data == null || data.isEmpty()) {
            return message;
        }

        Map<String, Object> kept = new LinkedHashMap<>();
        if (match == MessageOrigin.Match.SAME_ENDPOINT) {
            for (Map.Entry<String, Object> entry : data.entrySet()) {
                if (endpointKeys.contains(entry.getKey())) {
                    kept.put(entry.getKey(), entry.getValue());
                }
            }
        }

        if (kept.size() == data.size()) {
            return message;
        }

        return assistant.withProtocolState(protocol, state.copyWithData(kept));
    }
}
