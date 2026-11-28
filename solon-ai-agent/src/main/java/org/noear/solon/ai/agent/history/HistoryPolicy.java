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

import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.lang.Preview;

import java.util.List;

/**
 * 会话历史策略：决定新一轮开始时，把会话里的哪些历史、以什么形态交给模型
 *
 * <p>内置策略见 {@link HistoryPolicies}：</p>
 * <ul>
 *     <li>{@code finalOnly}：只带往轮的用户消息与最终答复（缺省，与旧版本逐字节一致）</li>
 *     <li>{@code digest}：最终答复后附工具记录</li>
 *     <li>{@code full}：回放往轮完整的工具调用与结果（opencode 方式）</li>
 *     <li>{@code tiered}：最近几轮完整、较早的摘要、更早的只留结论</li>
 * </ul>
 *
 * <p>策略实例必须不可变、线程安全，可在多个会话间共享。自定义策略通常包一层内置策略：
 * {@code requiredLevel} 转发给它，{@code load} 在它的结果上过滤或补充。</p>
 *
 * @author noear
 * @since 4.2.0
 */
@Preview("4.2.0")
public interface HistoryPolicy {
    /**
     * 本策略要回放的内容需要记录到哪一档（一轮按本轮生效策略的这一档记录；会话不支持旁路日志时 FULL 降为 DIGEST）
     */
    HistoryLevel requiredLevel();

    /**
     * 加载历史（放在本轮用户消息之前；返回的消息会被打上初心标记）
     *
     * @return 不能为 null
     */
    List<ChatMessage> load(HistoryLoadContext ctx);
}
