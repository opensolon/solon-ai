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
package org.noear.solon.ai.agent.react.intercept;

import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.lang.Preview;

import java.util.Collections;
import java.util.List;

/**
 * 压缩时的完整请求上下文（只读）
 *
 * <p>由 {@link ContextCompressionInterceptor} 在调用 {@link CompressionStrategy} 时提供，
 * 让策略可以沿用推理请求本身（系统提示、工具定义、原始消息）来生成摘要，从而复用提示词缓存。</p>
 *
 * @author noear
 * @since 4.2.1
 */
@Preview("4.2.1")
public class CompressionContext {
    private final String systemPrompt;
    private final List<ChatMessage> messages;
    private final int requestTokens;
    private final long contextLength;
    private final boolean force;

    public CompressionContext(String systemPrompt, List<ChatMessage> messages, int requestTokens,
                              long contextLength, boolean force) {
        this.systemPrompt = systemPrompt == null ? "" : systemPrompt;
        this.messages = messages == null ? Collections.emptyList() : Collections.unmodifiableList(messages);
        this.requestTokens = requestTokens;
        this.contextLength = contextLength;
        this.force = force;
    }

    /**
     * 本轮推理请求的系统提示
     */
    public String getSystemPrompt() {
        return systemPrompt;
    }

    /**
     * 压缩前的完整工作记忆（推理请求将发送的消息，不含系统提示；只读）
     */
    public List<ChatMessage> getMessages() {
        return messages;
    }

    /**
     * 推理请求的估算 Token 数（含系统提示、工具定义与消息）
     */
    public int getRequestTokens() {
        return requestTokens;
    }

    /**
     * 模型上下文窗口（Token）
     */
    public long getContextLength() {
        return contextLength;
    }

    /**
     * 是否为强制压缩（服务端刚因上下文超长拒绝了推理请求，原样重发同样会被拒绝）
     */
    public boolean isForce() {
        return force;
    }
}
