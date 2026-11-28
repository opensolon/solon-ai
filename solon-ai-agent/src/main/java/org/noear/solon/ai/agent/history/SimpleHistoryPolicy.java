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

import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.UserMessage;
import org.noear.solon.ai.chat.session.InMemoryChatSession;

import java.util.ArrayList;
import java.util.List;

/**
 * 只带往轮的用户消息与最终答复（缺省策略，与旧版本行为一致）
 *
 * <p>按 {@code sessionWindowSize} 取最近若干条消息，截断交给会话的
 * {@link AgentSession#getLatestMessages(int)}（内置会话会把起点退到用户消息、补全工具调用链），
 * 助手消息只保留文本与媒体。</p>
 *
 * <p>本轮消息可能已写入会话（在末尾）：多取这几条再去掉，截断点与写入本轮之前相同，
 * 所以写入前后加载的结果一致。</p>
 *
 * @author noear
 * @since 4.2.0
 */
final class SimpleHistoryPolicy implements HistoryPolicy {
    static final SimpleHistoryPolicy INSTANCE = new SimpleHistoryPolicy();

    private SimpleHistoryPolicy() {
    }

    @Override
    public HistoryLevel requiredLevel() {
        return HistoryLevel.FINAL;
    }

    @Override
    public List<ChatMessage> load(HistoryLoadContext ctx) {
        int window = ctx.getSessionWindowSize();
        if (window <= 0) {
            return new ArrayList<>();
        }

        AgentSession session = ctx.getSession();
        String runId = ctx.getCurrentRunId();
        List<ChatMessage> all = session.getMessages();
        int current = all == null ? 0 : currentTail(all, runId);

        List<ChatMessage> latest;
        if (current == 0) {
            latest = session.getLatestMessages(window);
        } else if (hasUser(all, all.size() - current)) {
            int size = window > Integer.MAX_VALUE - current ? Integer.MAX_VALUE : window + current;
            List<ChatMessage> got = session.getLatestMessages(size);
            latest = got.subList(0, got.size() - currentTail(got, runId));
        } else {
            //往轮一条用户消息都没有：会话会向后找到本轮的用户消息而截成空，改为按写入前的消息截取
            InMemoryChatSession prior = new InMemoryChatSession("prior", 0);
            prior.addMessage(all.subList(0, all.size() - current));
            latest = prior.getLatestMessages(window);
        }

        List<ChatMessage> out = new ArrayList<>(latest.size());
        for (ChatMessage message : latest) {
            if (HistoryRecorder.isInterrupted(message)) {
                //被中断的一轮：不回放取消文案（半截文本保留），补一条中断标记
                if (HistoryRecorder.isPartial(message)) {
                    out.add(sanitize(message));
                }
                out.add(HistoryRecorder.interruptedMarker(message));
                continue;
            }
            out.add(sanitize(message));
        }
        return out;
    }

    /**
     * 末尾连续属于本轮的消息条数
     */
    private static int currentTail(List<ChatMessage> messages, String runId) {
        if (runId == null) {
            return 0;
        }

        int count = 0;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (runId.equals(String.valueOf(messages.get(i).getMetadata().get(AgentTrace.META_RUN_ID)))) {
                count++;
            } else {
                break;
            }
        }
        return count;
    }

    private static boolean hasUser(List<ChatMessage> messages, int end) {
        for (int i = 0; i < end; i++) {
            if (messages.get(i) instanceof UserMessage) {
                return true;
            }
        }
        return false;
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
        return HistoryMode.SIMPLE.code();
    }
}
