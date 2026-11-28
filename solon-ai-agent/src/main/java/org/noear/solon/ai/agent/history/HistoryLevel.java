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

import org.noear.solon.lang.Preview;

/**
 * 一轮对话记录到会话里的历史档位（从少到多；由本轮生效策略的 {@link HistoryPolicy#requiredLevel()} 决定）
 *
 * <p>会话主消息流的格式在所有档位下都不变（只有用户消息与最终答复）：</p>
 * <ul>
 *     <li>{@link #FINAL}：只记最终答复（与旧版本一致）</li>
 *     <li>{@link #DIGEST}：另在最终答复的元数据里附一段紧凑的工具记录，任何会话实现都能用</li>
 *     <li>{@link #FULL}：在 DIGEST 的基础上，把完整的工具调用与结果写进会话的旁路日志
 *     （{@link RunJournal}）；会话不支持旁路日志时自动降为 DIGEST</li>
 * </ul>
 *
 * <p>与 {@link HistoryMode} 的区别：本枚举管「写」（这一轮记多少），模式管「读」（下一轮怎么回放）。
 * 内置模式要求的档位：</p>
 * <ul>
 *     <li>{@code simple} → FINAL；{@code digest} → DIGEST；{@code full} → FULL</li>
 *     <li>{@code tiered} → FULL（{@code fullRuns=0} 时 DIGEST；{@code fullRuns=0, digestRuns=0} 时 FINAL）</li>
 * </ul>
 *
 * @author noear
 * @since 4.2.0
 */
@Preview("4.2.0")
public enum HistoryLevel {
    /** 只记最终答复（simple 所需） */
    FINAL,
    /** 最终答复 + 元数据里的工具记录（digest 所需） */
    DIGEST,
    /** 再加旁路日志里的完整工具过程（full、tiered 所需） */
    FULL
}
