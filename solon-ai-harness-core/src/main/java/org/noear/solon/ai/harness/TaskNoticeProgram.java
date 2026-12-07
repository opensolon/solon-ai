/*
 * Copyright 2017-2026 noear.org and authors
 * Licensed under the Apache License, Version 2.0 (https://www.apache.org/licenses/LICENSE-2.0).
 */
package org.noear.solon.ai.harness;

import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.harness.agent.TaskTalent;
import org.noear.solon.ai.harness.inbox.ProgramRound;
import org.noear.solon.ai.harness.inbox.Rendered;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.lang.Internal;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 后台任务通知与程序轮次装配的内部桥接；任务队列不依赖输入流水线。 */
@Internal
public final class TaskNoticeProgram {
    private TaskNoticeProgram() {
    }

    public static void offer(HarnessEngine engine, AgentSession session, String key, Supplier<Notice> renderer) {
        String channel = TaskTalent.SOURCE_TASK_NOTICE;
        engine.submitProgram(session, ProgramRound.of(channel, () -> {
            Notice notice = renderer.get();
            if (notice == null) {
                return null;
            }
            return Rendered.of(HarnessInput.ofProgram(session, notice.text, channel).locale(notice.locale))
                    .stillValid(notice.valid).onReturned(notice.returned).onReasonStart(notice.reasonStart);
        }).coalesce(key).whenUnclaimed(ProgramRound.WhenUnclaimed.SKIP));
    }

    /** 结果因连续自动唤醒上限留到下次用户输入：只通知宿主展示，不开轮。 */
    public static void held(HarnessEngine engine, AgentSession session, List<Map<String, Object>> report) {
        engine.programInbox().held(session, TaskTalent.SOURCE_TASK_NOTICE, report);
    }

    public static final class Notice {
        private final String text;
        private final Locale locale;
        private final Supplier<Boolean> valid;
        private final Runnable returned;
        private final Consumer<ReActTrace> reasonStart;

        public Notice(String text, Locale locale, Supplier<Boolean> valid, Runnable returned,
                      Consumer<ReActTrace> reasonStart) {
            this.text = text;
            this.locale = locale;
            this.valid = valid;
            this.returned = returned;
            this.reasonStart = reasonStart;
        }
    }
}
