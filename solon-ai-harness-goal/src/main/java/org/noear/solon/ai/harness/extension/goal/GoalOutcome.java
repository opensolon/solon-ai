/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.harness.extension.goal;

import org.noear.solon.ai.harness.inbox.RoundResult;

import java.util.Locale;
import org.noear.solon.ai.harness.agent.TaskTalent;
import org.noear.solon.ai.talents.memory.MemoryTalent;

/**
 * Goal 调度结局：从收件箱读取真实文本、Token 和工具证据。已开始的失败原样进入异常分级。
 *
 * @author noear
 * @since 4.2.0
 */
public final class GoalOutcome {
    enum Kind {DONE, SKIP}

    private final Kind kind;
    private final String text;
    private final boolean hasToolCalls;
    private final long tokensUsed;

    private GoalOutcome(Kind kind, String text, boolean hasToolCalls, long tokensUsed) {
        this.kind = kind;
        this.text = text;
        this.hasToolCalls = hasToolCalls;
        this.tokensUsed = tokensUsed;
    }

    /**
     * 执行完成。
     *
     * @param finalText    本轮最终文本（null 记为空串）
     * @param hasToolCalls 本轮是否有成功的实际工具调用（不含 goal/task/memory 等内部工具）
     * @param tokensUsed   本轮消耗的 token
     */
    public static GoalOutcome done(String finalText, boolean hasToolCalls, long tokensUsed) {
        return new GoalOutcome(Kind.DONE, finalText == null ? "" : finalText, hasToolCalls, Math.max(0L, tokensUsed));
    }

    static GoalOutcome fromRound(RoundResult result) throws Exception {
        switch (result.getReason()) {
            case COMPLETED:
            case MAX_TURNS:
                String text = result.getFinalText();
                if (text == null || text.trim().isEmpty()) {
                    return skip("no final answer");
                }
                return done(text, result.getSucceededTools().stream().anyMatch(GoalOutcome::isEvidenceTool),
                        result.getTotalTokens());
            case FAILED:
                if (!result.isStarted()) {
                    return skip("not_started");
                }
                Throwable error = result.getError();
                if (error instanceof Exception) {
                    throw (Exception) error;
                }
                throw new IllegalStateException(error == null ? "goal round failed" : error.toString(), error);
            default:
                String cause = result.getDropCause();
                return skip(result.getReason().name().toLowerCase(Locale.ROOT) + (cause == null ? "" : ":" + cause));
        }
    }

    /**
     * 一次工具调用能否作为行动证据：内部工具（goal 自身、子代理委派 task / task_start 等、记忆）不算。
     *
     * <p>这里只过滤工具类型，调用方还需确保调用成功。</p>
     *
     * @since 4.2.0
     */
    public static boolean isEvidenceTool(String toolName) {
        if (toolName == null || toolName.isEmpty()) {
            return false;
        }
        return GoalTalent.isGoalTool(toolName) == false
                && TaskTalent.isTaskTool(toolName) == false
                && MemoryTalent.isMemoryTool(toolName) == false;
    }

    /** 本轮跳过，不计错误。@param reason 日志用原因 */
    public static GoalOutcome skip(String reason) {
        return new GoalOutcome(Kind.SKIP, reason, false, 0L);
    }

    boolean isSkipped() {
        return kind == Kind.SKIP;
    }

    /** done 时为最终文本；skip 时为原因。 */
    public String getText() {
        return text;
    }

    /** 本轮是否有实际工具证据（仅 done 有意义）。 */
    public boolean hasToolCalls() {
        return hasToolCalls;
    }

    /** 本轮 token 消耗（仅 done 有意义）。 */
    public long getTokensUsed() {
        return tokensUsed;
    }

    Kind kind() {
        return kind;
    }

    @Override
    public String toString() {
        return kind + (text == null ? "" : "(" + text + ")");
    }
}
