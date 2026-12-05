/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.harness.agent;

import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.lang.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 后台任务完成通知的唤醒处理器（经 {@link TaskTalent#addWakeHandler} 注册）。
 *
 * <p>父代理这一轮已结束、会话空闲时，有后台任务结束了：框架把结果合成一条自动通知交给本处理器，
 * 由宿主以一条输入开一轮（会话忙时进积压排队），父代理在这一轮里处理结果。输入的来源通道应为
 * {@link TaskTalent#SOURCE_TASK_NOTICE}（引擎据此把它写进用户消息的 {@code source}，宿主回放时不显示成用户气泡），
 * 不要识别命令与 @子代理。</p>
 *
 * <p>注册了处理器（并认领该会话）即表示后台任务可以跨轮存活；没有注册的会话保持「本轮结束即取消」。</p>
 *
 * <pre>{@code
 * engine.getTaskTalent().addWakeHandler("web", sid -> sid.startsWith("web-"), (session, notice, report, locale) -> {
 *     SubmitResult r = host.submit(tenant, session.getSessionId(), HarnessInput.of(notice)
 *             .origin(InputOrigin.channel(TaskTalent.SOURCE_TASK_NOTICE))
 *             .commandAware(false).agentAware(false).locale(locale));
 *     return r.getDisposition() == Disposition.STARTED || r.getDisposition() == Disposition.DEFERRED;
 * });
 * }</pre>
 *
 * @author noear
 * @since 4.2
 */
@FunctionalInterface
public interface TaskWakeHandler {
    /**
     * 用一条自动通知开一轮（在任务的 worker 线程或引擎收尾线程上调用，不要长时间阻塞）。
     *
     * @param session 父会话
     * @param notice  通知正文（提示语 + 各任务结果 + 其余未取回任务的状态），写给模型看的，宿主不要解析
     * @param report  任务报告（与正文对应，结构同 {@link TaskTalent#META_TASK_REPORT}），供宿主展示（如把上一轮的子任务卡片结算为终态）
     * @param locale  通知所用语言（发起任务那一轮的语言；null = 默认）
     * @return true = 已受理（开出一轮或进了积压）；false = 没受理（如待审批），结果留到下一轮推理前送达
     */
    boolean wake(AgentSession session, String notice, List<Map<String, Object>> report, @Nullable Locale locale);
}
