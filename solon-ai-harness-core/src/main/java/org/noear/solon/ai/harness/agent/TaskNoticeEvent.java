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
package org.noear.solon.ai.harness.agent;

import org.noear.solon.ai.agent.AbsAgentEvent;
import org.noear.solon.ai.agent.react.ReActTrace;

import java.util.List;
import java.util.Map;

/**
 * 后台任务结果在本轮推理前送达时（{@link TaskTalent} 把自动通知追加进工作记忆），推到父代理事件流的事件。
 *
 * <p>宿主据此展示这些任务的成败，典型用途是把上一轮留下的「后台运行中」任务结算为终态：跨轮的后台任务已与上一轮的
 * 事件流断开，它们的结束事件不会再推出来。本轮发起的任务结束事件照常推送，这里也会报到，重复结算无害。</p>
 *
 * <p>唤醒开新一轮的送达不发本事件，任务报告经 {@link TaskWakeHandler#wake} 交给宿主。本事件没有文本。</p>
 *
 * @author noear
 * @since 4.2.1
 */
public class TaskNoticeEvent extends AbsAgentEvent {
    private final List<Map<String, Object>> report;

    public TaskNoticeEvent(ReActTrace trace, List<Map<String, Object>> report) {
        super(trace.getRunId(), trace.getAgentName(), trace.getSession());
        this.report = report;
    }

    /**
     * 任务报告（结构同 {@link TaskTalent#META_TASK_REPORT}）：这次送达的在前，其余还没取回的在后
     */
    public List<Map<String, Object>> getReport() {
        return report;
    }
}
