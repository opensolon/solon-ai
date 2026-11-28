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
 * 会话旁路日志：按轮（runId）保存一轮里完整的工具调用与结果
 *
 * <p>旁路日志不进会话主消息流，因此旧版本、其它智能体（Simple / Team）与界面读到的会话格式都不变。
 * 一轮的日志只有在主消息流里存在该轮的最终答复、且答复带有提交标记时才会被回放，
 * 因此崩溃、中断、回退（rewind）、只复制主消息流的分叉留下的孤立日志都会被自动忽略。</p>
 *
 * <p>实现要求线程安全；追加按批次（一次工具调用批次：带工具调用的助手消息 + 全部结果）原子可见。</p>
 *
 * @author noear
 * @since 4.2.0
 */
@Preview("4.2.0")
public interface RunJournal {
    /**
     * 追加一个完整批次
     */
    void append(String runId, List<ChatMessage> batch);

    /**
     * 读取一轮的全部消息（按追加顺序；不存在时返回空列表）
     */
    List<ChatMessage> load(String runId);

    /**
     * 清空全部日志
     */
    void clear();
}
