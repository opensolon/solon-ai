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
package org.noear.solon.ai.agent.history;

import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 只带往轮的用户消息与最终答复（缺省策略，与旧版本行为一致）
 *
 * <p>按 {@code sessionWindowSize} 取最近若干条消息，助手消息只保留文本与媒体。</p>
 *
 * @author noear
 * @since 4.2.0
 */
final class FinalOnlyHistoryPolicy implements HistoryPolicy {
    static final FinalOnlyHistoryPolicy INSTANCE = new FinalOnlyHistoryPolicy();

    private FinalOnlyHistoryPolicy() {
    }

    @Override
    public HistoryLevel requiredLevel() {
        return HistoryLevel.FINAL;
    }

    @Override
    public List<ChatMessage> load(HistoryLoadContext ctx) {
        List<ChatMessage> list = new ArrayList<>();
        if (ctx.getSessionWindowSize() <= 0) {
            return list;
        }

        String current = ctx.getCurrentRunId();
        for (ChatMessage message : ctx.getSession().getLatestMessages(ctx.getSessionWindowSize())) {
            if (current != null && current.equals(String.valueOf(message.getMetadata().get(AgentTrace.META_RUN_ID)))) {
                continue; //本轮（已写入会话的本轮用户消息）
            }
            list.add(sanitize(message));
        }
        return list;
    }

    /**
     * 历史里的助手消息只保留文本与媒体（推理内容、工具调用、方言协议状态都去掉）
     */
    private static ChatMessage sanitize(ChatMessage message) {
        if (message instanceof AssistantMessage) {
            AssistantMessage message1 = (AssistantMessage) message;

            return new AssistantMessage(message1.getText(), "", null, message1.getBlocks());
        } else {
            return message;
        }
    }

    @Override
    public String toString() {
        return HistoryMode.FINAL.code();
    }
}
