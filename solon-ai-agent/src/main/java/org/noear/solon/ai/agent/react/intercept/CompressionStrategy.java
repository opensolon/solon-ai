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

import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.message.ChatMessage;
import java.util.List;

/**
 * 语义压缩策略接口
 *
 * @author noear
 * @since 3.9.4
 */
@FunctionalInterface
public interface CompressionStrategy {
    /**
     * 对即将移出滑动窗口的消息进行压缩
     *
     * <p>入参列表及其中消息均视为只读；实现不得修改共享消息，且应优先返回新构造的结果。
     * 编排器会把返回值投影为脱离原对象的安全压缩消息。</p>
     *
     * @param messagesToCompress 判定为“过期”的消息段（只读）
     * @param context            本次压缩的请求上下文（系统提示、完整工作记忆、估算 Token、上下文窗口、是否强制压缩）；
     *                           可为 null（例如直接调用策略时），此时实现应退化为只依据 {@code messagesToCompress} 工作
     * @return 返回一条包含压缩结果的消息（通常是 UserMessage），若返回 null 则仅执行物理截断
     */
    ChatMessage compress(ChatModel chatModel, int maxRetries, ReActTrace trace,
                         List<ChatMessage> messagesToCompress, CompressionContext context);
}