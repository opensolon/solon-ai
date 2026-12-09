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
package org.noear.solon.ai.llm.dialect.anthropic;

import org.noear.solon.Utils;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.MessageProtocolState;
import org.noear.solon.ai.chat.message.MessageSemanticHasher;
import org.noear.solon.ai.chat.message.ProtocolStateReplay;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Anthropic Messages 历史回放状态支持。
 * <p>集中处理新协议状态、版本/语义校验与旧 {@code contentRaw} 兼容，避免请求构建器散落兼容分支。</p>
 *
 * @since 4.1
 */
final class AnthropicMessageStateSupport {
    static final String PROTOCOL_ID = "anthropic.messages";
    static final int VERSION = 1;

    /**
     * 端点级的键：服务端工具块与容器属于端点（账号），同一端点换模型仍可回放；
     * 其余（thinking 签名、redacted thinking、有序原始块）只对产生它的模型有效
     */
    static final List<String> ENDPOINT_SCOPED_KEYS = Arrays.asList(
            AnthropicResponseParser.SERVER_BLOCKS_RAW_KEY,
            AnthropicResponseParser.CONTAINER_RAW_KEY);

    private AnthropicMessageStateSupport() {
    }

    /**
     * 按产生者去掉目标不能回放的协议数据（同一模型或产生者未知时原样返回）。
     *
     * @since 4.3.0
     */
    static List<ChatMessage> filterForTarget(List<ChatMessage> messages, ChatConfig target) {
        return ProtocolStateReplay.filter(messages, target, PROTOCOL_ID, ENDPOINT_SCOPED_KEYS);
    }

    static MessageProtocolState createState(Map<String, Object> data) {
        if (Utils.isEmpty(data)) {
            return null;
        }
        return new MessageProtocolState(VERSION, new LinkedHashMap<>(data));
    }

    /**
     * 解析可回放数据。新状态存在但版本或语义无效时直接降级，不再回退可能同样陈旧的旧 raw。
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> resolveData(AssistantMessage message) {
        if (message == null) {
            return null;
        }

        MessageProtocolState state = message.getProtocolState(PROTOCOL_ID);
        if (state != null) {
            if (state.getVersion() != VERSION || !MessageSemanticHasher.matches(message, state)) {
                return null;
            }
            return Utils.isEmpty(state.getData()) ? null : state.getData();
        }

        // 旧持久化数据兼容：只由 Anthropic 方言解释，不在 core 反序列化阶段猜测供应商。
        Object legacy = message.getContentRaw();
        if (legacy instanceof Map && isLegacyAnthropicData((Map<?, ?>) legacy)) {
            return (Map<String, Object>) legacy;
        }
        return null;
    }

    private static boolean isLegacyAnthropicData(Map<?, ?> data) {
        return data.containsKey("thinkingSignature")
                || data.containsKey("redactedThinkingBlocks")
                || data.containsKey("redactedThinkingData")
                || data.containsKey(AnthropicResponseParser.CONTENT_BLOCKS_RAW_KEY)
                || data.containsKey(AnthropicResponseParser.SERVER_BLOCKS_RAW_KEY)
                || data.containsKey(AnthropicResponseParser.CONTAINER_RAW_KEY);
    }

    static boolean hasReplayableState(AssistantMessage message) {
        return Utils.isNotEmpty(resolveData(message));
    }
}
