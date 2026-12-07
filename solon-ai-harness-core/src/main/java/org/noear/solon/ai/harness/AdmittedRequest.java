/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.harness;

import org.noear.solon.ai.agent.AgentEvent;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.react.ReActAgent;
import org.noear.solon.ai.agent.react.ReActRequest;
import org.noear.solon.ai.agent.react.ReActResponse;
import org.noear.solon.ai.agent.react.LlmErrorEvent;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.ToolMessage;
import org.noear.solon.ai.harness.hitl.HitlCard;
import org.noear.solon.ai.harness.inbox.ProgramRequestState;
import org.noear.solon.ai.harness.inbox.RoundResult;
import org.noear.solon.ai.harness.inbox.RoundResult.Reason;
import org.noear.solon.ai.agent.session.SessionRuns;
import org.noear.solon.ai.harness.agent.TaskTalent;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.lang.Nullable;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 携带受理占位的请求（包内）：引擎装配的每个请求都是它。
 *
 * <p>占位跟着请求走，宿主不接触凭据：</p>
 * <ul>
 *     <li>{@link #stream()}：订阅信号自上游向下游传递，父类登记运行流（{@code SessionRuns.attach}）
 *         一定先于这里的释放——「已释放、未登记」的空档不存在，宿主把订阅调度到别的线程也安全；
 *         {@code doFinally} 再释放一次兜底（幂等）；</li>
 *     <li>{@link #call()}：执行结束释放（执行期间同时算受理中与忙，两者都是占用，无副作用）；</li>
 *     <li>宿主拿到 TASK 决定不执行时经 {@code InputOutcome#discard()} 释放；再兜底有中断清除与占位时限。</li>
 * </ul>
 *
 * <p>宿主经 {@code InputOutcome#afterRun(Runnable)} 登记的回调在父类注销运行句柄之后执行
 * （见 {@link ReActRequest#afterRun()}）：那时会话已不再因本轮而忙，续发积压此时才判得到空闲。</p>
 *
 * <p><b>引擎级活动</b>（{@code HarnessEngine#isQuiescent} 据此判断能不能回收）：从受理到本轮的回调执行完，
 * 引擎都不静默——受理之后、开流之前算占位（登记在引擎的受理表里），开流之后算运行计数；
 * 运行计数在回调执行完之后才减。否则引擎会在两个空档里被判为可回收：订阅之前（计数还没加），
 * 以及流结束之后、续发还没开出下一轮之前（外层 {@code doFinally} 先于父类注销运行句柄执行）。</p>
 *
 * <p><b>后台子任务兜底</b>：每次运行结束（先于宿主回调）收尾本会话还没结束的后台子任务（{@link TaskTalent#endRound}）。
 * 正常结束时拦截器已经收过，这里什么都不做；父代理异常退出时拦截器的结束回调被跳过，靠这里取消。</p>
 *
 * @author noear
 * @since 4.2.0
 */
final class AdmittedRequest extends ReActRequest implements ProgramRequestState {
    private static final Logger LOG = LoggerFactory.getLogger(AdmittedRequest.class);

    private final AtomicReference<AdmissionGate.Hold> hold = new AtomicReference<>();
    /** 运行句柄注销后的宿主回调（每次运行结束都执行；通常只有一次运行） */
    private final List<Runnable> afterRunHooks = new CopyOnWriteArrayList<>();
    /** 引擎级运行计数（供 {@code HarnessEngine#isQuiescent} 判定空闲回收） */
    private final AtomicInteger activeRuns;
    /** 引擎级受理表：已受理、尚未开流的请求所持的占位 */
    private final Set<AdmissionGate.Hold> admissions;
    /**
     * 本请求已计入运行计数、回调尚未执行完的流式运行数（每次订阅加一，afterRun 执行完减一）。
     *
     * <p>两条路径必须各自减、不能合并到 {@link #afterRun()}：同步调用时父类的 init 在 try 之外，
     * init 抛异常则 afterRun 不会执行，合并就会漏减（引擎永远不回收）；而 call() 的 finally 里那次减
     * 正好覆盖「占位已释放、call() 未返回」这段窗口，宿主的续发就发生在这里。</p>
     */
    private final AtomicInteger countedStreams = new AtomicInteger();
    /** 收尾后台子任务（null = 不收尾） */
    private final TaskTalent taskTalent;
    /** 本请求的会话（父类不公开，这里记一份供收尾用） */
    private volatile AgentSession session;
    private final ProgramInbox inbox;
    private final AtomicBoolean programOpened = new AtomicBoolean();
    private ProgramInbox.Attempt program;
    private volatile boolean programAttached;
    private volatile RoundResult programResult;
    private volatile Throwable programError;

    AdmittedRequest(ReActAgent agent,
                    @Nullable Prompt prompt,
                    AtomicInteger activeRuns,
                    Set<AdmissionGate.Hold> admissions,
                    @Nullable TaskTalent taskTalent,
                    ProgramInbox inbox) {
        super(agent, prompt);
        this.activeRuns = activeRuns;
        this.admissions = admissions;
        this.taskTalent = taskTalent;
        this.inbox = inbox;
    }

    @Override
    public ReActRequest session(AgentSession session) {
        this.session = session;
        return super.session(session);
    }

    /** 挂上受理占位（仅 handle 第 0 步占到时），并登记到引擎的受理表。 */
    void bind(AdmissionGate.Hold hold) {
        // 顺带清掉已失效的登记（宿主拿到 TASK 既不订阅也不 discard、被中断清除或到时限的占位）：
        // 不走引擎池、没人调 isQuiescent 的单引擎部署里，受理表的规模也只等于在途受理数
        admissions.removeIf(h -> h.getAsBoolean() == false);
        admissions.add(hold);
        AdmissionGate.Hold previous = this.hold.getAndSet(hold);
        if (previous != null && previous != hold) {
            admissions.remove(previous);
            previous.close();
        }
    }

    boolean hasAdmission() {
        AdmissionGate.Hold current = hold.get();
        return current != null && current.getAsBoolean();
    }

    /** 登记运行句柄注销后的回调（须在开流 / 调用前登记）。 */
    void addAfterRun(Runnable hook) {
        if (hook != null) {
            afterRunHooks.add(hook);
        }
    }

    void bindProgram(ProgramInbox.Attempt attempt) {
        program = attempt;
    }

    @Override
    public boolean isProgramCancelled() {
        return program != null && program.isCancelledBeforeOpen();
    }

    @Override
    public Attachment programAttachment() {
        if (program == null) {
            return Attachment.NOT_PROGRAM;
        }
        return programAttached ? Attachment.ATTACHED : Attachment.NOT_ATTACHED;
    }

    @Override
    protected boolean waitForExecutionExit() {
        return program != null;
    }

    @Override
    protected void beforeFirstReason() {
        // 延迟写入的通知还持有结果领取；普通程序轮仍以受理通过为执行边界。
        if (deferPromptMessages() && !program.rendered.isStillValid()) {
            throw new IllegalStateException("Task notice is no longer current");
        }
    }

    @Override
    protected Consumer<ReActTrace> reasonStartObserver() {
        if (program == null) {
            return null;
        }
        Consumer<ReActTrace> callback = program.rendered.reasonStartCallback();
        return trace -> {
            if (callback != null) {
                callback.accept(trace);
            }
            program.markStarted();
        };
    }

    @Override
    protected boolean deferPromptMessages() {
        return program != null && program.rendered.reasonStartCallback() != null;
    }

    @Override
    protected boolean attachRun(AgentSession session, Disposable run, int generation) {
        if (program == null) {
            return super.attachRun(session, run, generation);
        }
        if (!program.attach(session, run)) {
            return false;
        }
        programAttached = true;
        return true;
    }

    @Override
    protected void onExecutionResult(ReActTrace trace, ReActOptions runOptions) {
        if (program == null || !program.isStarted() || trace == null || trace.getOptions() != runOptions
                || isExecutionCancelled()) {
            return;
        }
        Reason reason;
        Throwable error = null;
        if (HitlCard.pendingCount(session) > 0) {
            reason = Reason.SUSPENDED;
        } else if (trace.getExtra(LlmErrorEvent.TRACE_ERROR_TYPE_KEY) != null || trace.isAbnormal()) {
            reason = trace.getExtra(LlmErrorEvent.TRACE_ERROR_TYPE_KEY) == null && trace.isMaxTurnsReached()
                    ? Reason.MAX_TURNS : Reason.FAILED;
            if (reason == Reason.FAILED) {
                error = new IllegalStateException(trace.getFinalAnswer());
            }
        } else {
            reason = Reason.COMPLETED;
        }
        List<String> tools = new ArrayList<>();
        for (ChatMessage message : trace.getWorkingMemory().getMessages()) {
            if (message instanceof ToolMessage && !((ToolMessage) message).isError()) {
                tools.add(((ToolMessage) message).getName());
            }
        }
        programResult = new RoundResult(reason, null, true, trace.getFinalAnswer(),
                trace.getMetrics().getTotalTokens(), tools, error);
    }

    @Override
    protected void onExecutionError(Throwable error) {
        if (program != null) {
            programError = error;
        }
    }

    private RoundResult programResult() {
        boolean started = program.isStarted();
        if (isExecutionCancelled()) {
            return new RoundResult(Reason.CANCELLED, started ? "stopped" : "not_started", started, null,
                    0, Collections.emptyList(), null);
        }
        if (programError != null) {
            return new RoundResult(Reason.FAILED, started ? null : "not_started", started, null,
                    0, Collections.emptyList(), programError);
        }
        if (!started) {
            return ProgramInbox.result(Reason.CANCELLED, "not_started");
        }
        if (programResult != null) {
            return programResult;
        }
        return new RoundResult(Reason.FAILED, null, true, null, 0, Collections.emptyList(),
                new IllegalStateException("Program run ended without its own result"));
    }

    @Override
    protected void afterRun() {
        // 占位此前已在订阅 / 调用结束时释放；再释放一次兜底（幂等），确保回调里会话可受理
        release();
        endBackgroundTasks();
        try {
            for (Runnable hook : afterRunHooks) {
                try {
                    hook.run();
                } catch (Throwable e) {
                    LOG.warn("[Harness] afterRun hook failed", e);
                }
            }
        } finally {
            try {
                if (program != null) {
                    program.ended(programResult());
                    // 未登记运行句柄：初始化失败或订阅时凭据失效，仍可能在 READY。
                    if (programError != null) {
                        program.failedBeforeOpen(programError);
                    } else {
                        program.discard();
                    }
                }
                inbox.pump(session);
            } finally {
                // 宿主续发回调也计入运行期间，避免中途被引擎池回收。
                if (decrementIfPositive(countedStreams)) {
                    activeRuns.decrementAndGet();
                }
            }
        }
    }

    /**
     * 兜底收尾本会话的后台子任务。会话又有运行流（下一轮已经开出）就不动：那时剩下的任务可能属于新一轮，
     * 交给新一轮结束时收尾。
     */
    private void endBackgroundTasks() {
        AgentSession s = session;
        if (taskTalent == null || s == null || SessionRuns.isBusy(s)) {
            return;
        }

        try {
            taskTalent.endRound(s);
        } catch (Throwable e) {
            LOG.warn("[Harness] background subtask cleanup failed: session={}", s.getSessionId(), e);
        }
    }

    void discard() {
        if (program == null) {
            release();
            inbox.pump(session);
        } else {
            program.discard();
            // 已开流的请求由执行终态释放（discard 不停流）。
            AdmissionGate.Hold current = hold.get();
            if (current != null && !current.getAsBoolean()) {
                release();
            }
        }
    }

    /** 释放受理占位（幂等）。 */
    void release() {
        AdmissionGate.Hold t = hold.getAndSet(null);
        if (t != null) {
            admissions.remove(t);
            t.close();
        }
    }

    /**
     * 流式执行：订阅时先计数、再释放占位（中间没有「两边都不算」的空档）；计数在 {@link #afterRun()} 里减。
     *
     * <p>父类每次订阅终止（完成 / 出错 / 取消）都回调一次 afterRun，与这里的每次订阅一一对应；
     * 父类的订阅工厂只分配对象，不会在订阅之前失败，所以不存在「计上了却等不到 afterRun」的订阅。</p>
     */
    @Override
    public Flux<AgentEvent> stream() {
        if (program == null) {
            return countedStream();
        }
        return Flux.defer(() -> {
            if (!openProgram()) {
                return Flux.empty();
            }
            try {
                return countedStream();
            } catch (Throwable error) {
                // init 抛错时父类尚未创建流。与正常流一样，先通知宿主终态，再续发积压。
                onExecutionError(error);
                countedStreams.incrementAndGet();
                activeRuns.incrementAndGet();
                release();
                return Flux.<AgentEvent>error(error).doFinally(signal -> afterRun());
            }
        });
    }

    private boolean openProgram() {
        if (!programOpened.compareAndSet(false, true)) {
            return false;
        }
        if (!program.canOpen()) {
            program.discard();
            release();
            return false;
        }
        return true;
    }

    private Flux<AgentEvent> countedStream() {
        return super.stream()
                .doOnSubscribe(s -> {
                    countedStreams.incrementAndGet();
                    activeRuns.incrementAndGet();
                    release();
                })
                .doFinally(s -> release());
    }

    @Override
    public ReActResponse call() throws Throwable {
        if (program != null && !openProgram()) {
            throw new IllegalStateException("Program request is no longer admitted");
        }
        activeRuns.incrementAndGet();
        try {
            return super.call();
        } catch (Throwable error) {
            if (program != null) {
                release();
                program.failedBeforeOpen(error);
            }
            throw error;
        } finally {
            // 父类在返回前已执行 afterRun（回调在计数之内）；init 抛异常时走不到 afterRun，由这里减
            activeRuns.decrementAndGet();
            release();
            inbox.pump(session);
        }
    }

    private static boolean decrementIfPositive(AtomicInteger counter) {
        while (true) {
            int n = counter.get();
            if (n <= 0) {
                return false;
            }
            if (counter.compareAndSet(n, n - 1)) {
                return true;
            }
        }
    }
}
