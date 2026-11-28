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
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;

import java.util.Objects;
import java.util.function.Predicate;

/**
 * 历史加载上下文（不可变）
 *
 * @author noear
 * @since 4.2.0
 */
@Preview("4.2.0")
public final class HistoryLoadContext {
    private final AgentSession session;
    private final int sessionWindowSize;
    private final String style;
    private final Predicate<String> toolAvailable;
    private final long tokenThreshold;
    private final String currentRunId;

    /**
     * @param session           会话
     * @param sessionWindowSize 会话窗口（finalOnly 按条数截取时使用）
     * @param style             当前工具调用风格（{@code ReActStyle} 的名字，如 NATIVE_TOOL / TEXT；与记录时不同的轮次不完整回放）
     * @param toolAvailable     当前工具集里是否有这个工具（null 表示不检查）
     * @param tokenThreshold    压缩阈值（模型上下文 × 压缩比例，与上下文压缩同口径；历史预算按它的百分比计算，最小 1）
     * @param currentRunId      本轮的 runId（本轮用户消息可能已写入会话，加载时要排除；可为 null）
     */
    public HistoryLoadContext(AgentSession session, int sessionWindowSize, String style,
                              @Nullable Predicate<String> toolAvailable, long tokenThreshold,
                              @Nullable String currentRunId) {
        this.session = Objects.requireNonNull(session, "session");
        this.sessionWindowSize = sessionWindowSize;
        this.style = style;
        this.toolAvailable = toolAvailable;
        this.tokenThreshold = Math.max(1L, tokenThreshold);
        this.currentRunId = currentRunId;
    }

    public AgentSession getSession() {
        return session;
    }

    public int getSessionWindowSize() {
        return sessionWindowSize;
    }

    public String getStyle() {
        return style;
    }

    public boolean isToolAvailable(String toolName) {
        return toolAvailable == null || toolAvailable.test(toolName);
    }

    /**
     * 压缩阈值（模型上下文 × 压缩比例）
     */
    public long getTokenThreshold() {
        return tokenThreshold;
    }

    /**
     * 本轮的 runId（可为 null）
     */
    public @Nullable String getCurrentRunId() {
        return currentRunId;
    }
}
