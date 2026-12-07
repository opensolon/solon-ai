/*
 * Copyright 2017-2026 noear.org and authors
 * Licensed under the Apache License, Version 2.0 (https://www.apache.org/licenses/LICENSE-2.0).
 */
package org.noear.solon.ai.harness.inbox;

import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.lang.Preview;

import java.util.List;
import java.util.Map;

/**
 * 宿主派发入口：把输入交给宿主执行器，由宿主调用 handle，并执行或 discard 已受理的请求。
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
@FunctionalInterface
public interface ProgramDispatcher {
    /** 不等待轮次结束；抛异常表示未派出。 */
    void dispatch(HarnessInput input);

    /**
     * 有程序内容这次没有开轮（如后台任务结果达到连续自动唤醒上限），留到用户下次输入时送达。
     *
     * <p>只用于展示（例如把任务卡标为已完成并提示「结果待送达」），不要在这里开轮；不得阻塞，
     * 可能在任务线程上调用。同一批内容可能多次通知（报告随新完成的任务增长）。缺省忽略。</p>
     *
     * @param session 所属会话
     * @param channel 来源通道（后台任务为 {@code task_notification}）
     * @param report  待送达内容的报告（后台任务同 {@code TaskNoticeEvent#getReport()} 的结构）
     * @since 4.3.0
     */
    default void held(AgentSession session, String channel, List<Map<String, Object>> report) {
    }
}
