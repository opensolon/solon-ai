/*
 * Copyright 2017-2026 noear.org and authors
 * Licensed under the Apache License, Version 2.0 (https://www.apache.org/licenses/LICENSE-2.0).
 */
package org.noear.solon.ai.harness;

import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.session.SessionRuns;
import org.noear.solon.ai.harness.inbox.ProgramDispatcher;
import org.noear.solon.ai.harness.inbox.ProgramRound;
import org.noear.solon.ai.harness.inbox.Rendered;
import org.noear.solon.ai.harness.inbox.RoundResult;
import org.noear.solon.ai.harness.inbox.RoundResult.Reason;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.InputOutcome;
import org.noear.solon.ai.harness.input.RejectReason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/** 内存收件箱。Box 的状态变更与受理共用会话锁，渲染、派发、结算回调均在锁外。 */
final class ProgramInbox {
    private static final Logger LOG = LoggerFactory.getLogger(ProgramInbox.class);
    private static final int MAX_ATTEMPTS = 3;
    private static final int MAX_SWEEP_THREADS = 64;

    private enum Phase { RENDERING, OFFERED, CLAIMED, READY, EXECUTING, RETURNING }

    private static final class Registration {
        final String channel;
        final Predicate<String> claim;
        final ProgramDispatcher dispatcher;

        Registration(String channel, Predicate<String> claim, ProgramDispatcher dispatcher) {
            this.channel = channel;
            this.claim = claim;
            this.dispatcher = dispatcher;
        }
    }

    private static final class Item {
        final ProgramRound round;
        final CompletableFuture<RoundResult> future = new CompletableFuture<>();
        int attempts;
        long retryAt;

        Item(ProgramRound round) {
            this.round = round;
        }
    }

    private static final class Box {
        final AgentSession session;
        final String id;
        final Deque<Item> queue = new ArrayDeque<>();
        Attempt active;
        final AtomicBoolean sweepScheduled = new AtomicBoolean();

        Box(AgentSession session, String id) {
            this.session = session;
            this.id = id;
        }
    }

    /** 每次派发独立的票据身份与回调状态，退回后绝不复用。 */
    final class Attempt {
        private final Box box;
        private final Item item;
        private final Object ticket = new Object();
        private Phase phase = Phase.RENDERING;
        private long expiresAt;
        private int cancelGen;
        private AdmissionGate.Hold hold;
        private Disposable run;
        private String cancelled;
        private volatile boolean started;
        Rendered rendered;

        Attempt(Box box, Item item) {
            this.box = box;
            this.item = item;
            item.attempts++;
            renewDeadline();
        }

        private void renewDeadline() {
            expiresAt = System.nanoTime() + timeoutNanos;
        }

        private boolean expired() {
            return System.nanoTime() - expiresAt >= 0;
        }

        boolean canAssemble(AdmissionGate.Hold hold) {
            synchronized (box.session.attrs()) {
                return mayAdmit() && hold.getAsBoolean();
            }
        }

        // 与受理同时绑定，巡检和取消可在装配尚未返回时释放占位。
        void bindHold(AdmissionGate.Hold hold) {
            this.hold = hold;
        }

        boolean admitted(Runnable commit) {
            if (!canAssemble(hold)) {
                return false;
            }
            runQuietly(rendered.admittedCallback());
            synchronized (box.session.attrs()) {
                if (!mayAdmit() || !hold.getAsBoolean()) {
                    return false;
                }
                commit.run();
                phase = Phase.READY;
                return true;
            }
        }

        boolean mayAdmit() {
            return phase == Phase.CLAIMED && cancellation() == null && !expired();
        }

        boolean attach(AgentSession session, Disposable handle) {
            synchronized (box.session.attrs()) {
                if (session != box.session || phase != Phase.READY || cancellation() != null || !hold.getAsBoolean()) {
                    return false;
                }
                if (!SessionRuns.attach(session, handle, cancelGen, true)) {
                    return false;
                }
                run = handle;
                phase = Phase.EXECUTING;
                return true;
            }
        }

        boolean canOpen() {
            synchronized (box.session.attrs()) {
                return phase == Phase.READY && cancellation() == null && hold.getAsBoolean();
            }
        }

        boolean isCancelledBeforeOpen() {
            synchronized (box.session.attrs()) {
                return phase != Phase.READY || cancellation() != null || hold == null || !hold.getAsBoolean();
            }
        }

        void discard() {
            finish(this, Phase.READY, result(Reason.CANCELLED, "discarded"), false);
        }

        void markStarted() {
            started = true;
        }

        boolean isStarted() {
            return started;
        }

        void ended(RoundResult result) {
            finish(this, Phase.EXECUTING, result, false);
        }

        void failedBeforeOpen(Throwable error) {
            finish(this, Phase.READY, failed("not_started", error), false);
        }

        private String cancellation() {
            String stopping = unavailable(box.id);
            if (stopping != null) {
                return stopping;
            }
            if (cancelled != null) {
                return cancelled;
            }
            if (phase != Phase.EXECUTING && item.future.isCancelled()) {
                return "cancelled";
            }
            return null;
        }
    }

    private final HarnessEngine engine;
    private final SessionControl sessions;
    private final Map<String, Box> boxes = new ConcurrentHashMap<>();
    private final Set<String> removed = ConcurrentHashMap.newKeySet();
    private final List<Registration> dispatchers = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService sweeper;
    private final ExecutorService workers;
    private final ThreadPoolExecutor sweepWorkers;
    private final AtomicBoolean sweeping = new AtomicBoolean();
    private final long timeoutNanos;
    private final long sweepMs;
    private final int maxQueued;

    ProgramInbox(HarnessEngine engine, SessionControl sessions, long timeoutMs, long sweepMs, int maxQueued, int threads) {
        this.engine = engine;
        this.sessions = sessions;
        this.timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        this.sweepMs = sweepMs;
        this.maxQueued = maxQueued;
        this.sweeper = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "program-sweep"));
        // 回调在锁外执行，但用户回调可能长时间阻塞；隔离会话并限制巡检线程数。
        // SynchronousQueue：有空闲线程就直接交给它，全忙才新建（至多 MAX_SWEEP_THREADS），再满则拒绝本次扫描，
        // scheduleSweep 复位标记，下一个巡检周期重试。核心线程 0 + 30 秒回收：不能用 core = max，
        // 否则线程池在每个任务到来时都新建线程，缺省 2 秒一次的扫描会把空闲线程撑到上限（P6 长稳：4 引擎轻负载曾常驻 256）。
        this.sweepWorkers = new ThreadPoolExecutor(0, MAX_SWEEP_THREADS, 30, TimeUnit.SECONDS,
                new SynchronousQueue<>(), r -> daemon(r, "program-sweep-session"));
        this.workers = new ThreadPoolExecutor(0, threads, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
                r -> daemon(r, "program-dispatch"));
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    void addDispatcher(String channel, Predicate<String> claim, ProgramDispatcher dispatcher) {
        Objects.requireNonNull(channel, "channel");
        if (channel.trim().isEmpty()) {
            throw new IllegalArgumentException("channel is empty");
        }
        dispatchers.add(new Registration(channel, claim, Objects.requireNonNull(dispatcher, "dispatcher")));
    }

    private ProgramDispatcher dispatcherOf(String id) {
        for (Registration entry : dispatchers) {
            try {
                if (entry.claim == null || entry.claim.test(id)) {
                    return entry.dispatcher;
                }
            } catch (Throwable e) {
                LOG.warn("[Harness][program] claim failed: channel={}, session={}", entry.channel, id, e);
            }
        }
        return null;
    }

    /** 程序内容这次不开轮：交给认领该会话的派发器做展示；没人认领、引擎已关或会话已删时忽略。 */
    void held(AgentSession session, String channel, List<Map<String, Object>> report) {
        String id = session == null ? null : session.getSessionId();
        if (id == null || unavailable(id) != null) {
            return;
        }
        ProgramDispatcher dispatcher = dispatcherOf(id);
        if (dispatcher == null) {
            return;
        }
        try {
            dispatcher.held(session, channel, report);
        } catch (Throwable e) {
            LOG.warn("[Harness][program] held notice failed: session={}, channel={}", id, channel, e);
        }
    }

    CompletableFuture<RoundResult> offer(AgentSession session, ProgramRound round) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(round, "round");
        String id = Objects.requireNonNull(session.getSessionId(), "session id");
        String unavailable = unavailable(id);
        if (unavailable != null) {
            return done(Reason.CANCELLED, unavailable);
        }
        if (round.whenUnclaimed() == ProgramRound.WhenUnclaimed.SKIP && dispatcherOf(id) == null) {
            unavailable = unavailable(id);
            return unavailable == null ? done(Reason.DROPPED, "unclaimed") : done(Reason.CANCELLED, unavailable);
        }

        Item item = new Item(round);
        Attempt dispatch = null;
        RoundResult refusal = null;
        synchronized (session.attrs()) {
            Box box = boxes.get(id);
            if (box == null) {
                Box created = new Box(session, id);
                Box existing = boxes.putIfAbsent(id, created);
                box = existing == null ? created : existing;
            }
            unavailable = unavailable(id);
            if (box.session != session) {
                refusal = unavailable == null ? result(Reason.DROPPED, "session_mismatch") : result(Reason.CANCELLED, unavailable);
            } else {
                box.queue.removeIf(q -> q.future.isDone());
                if (unavailable != null) {
                    refusal = result(Reason.CANCELLED, unavailable);
                } else if (round.whenBusy() == ProgramRound.WhenBusy.DROP) {
                    if (box.active != null || !box.queue.isEmpty() || !sessions.programDispatchable(session)) {
                        refusal = result(Reason.DROPPED, "busy");
                    } else {
                        dispatch = box.active = new Attempt(box, item);
                    }
                } else {
                    Item queued = findQueued(box, round);
                    if (queued != null) {
                        item = queued;
                    } else if (box.queue.size() >= maxQueued) {
                        refusal = result(Reason.DROPPED, "overflow");
                    } else {
                        box.queue.addLast(item);
                    }
                }
                prune(box);
            }
        }
        if (refusal != null) {
            if ("overflow".equals(refusal.getDropCause())) {
                LOG.warn("[Harness][program] inbox full: session={}, channel={}", id, round.channel());
            }
            return CompletableFuture.completedFuture(refusal);
        }
        ensureSweep();
        if (dispatch != null) {
            schedule(dispatch);
        } else {
            pump(session);
        }
        return item.future;
    }

    private static Item findQueued(Box box, ProgramRound round) {
        if (round.coalesceKey() != null) {
            for (Item queued : box.queue) {
                if (round.channel().equals(queued.round.channel()) && round.coalesceKey().equals(queued.round.coalesceKey())) {
                    return queued;
                }
            }
        }
        return null;
    }

    private void ensureSweep() {
        if (sweepMs > 0 && sweeping.compareAndSet(false, true)) {
            try {
                sweeper.scheduleWithFixedDelay(this::sweep, sweepMs, sweepMs, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                if (!engine.isClosed()) {
                    throw e;
                }
            }
        }
    }

    void pump(AgentSession session) {
        if (session == null || boxes.isEmpty()) {
            return;
        }
        Box box = boxes.get(session.getSessionId());
        if (box == null || box.session != session) {
            return;
        }
        Attempt attempt;
        synchronized (session.attrs()) {
            if (boxes.get(box.id) != box || unavailable(box.id) != null || box.active != null) {
                return;
            }
            box.queue.removeIf(q -> q.future.isDone());
            Item head = box.queue.peekFirst();
            if (head == null) {
                prune(box);
                return;
            }
            if ((head.attempts > 0 && System.nanoTime() - head.retryAt < 0) || !sessions.programDispatchable(session)) {
                return;
            }
            box.queue.removeFirst();
            attempt = box.active = new Attempt(box, head);
        }
        schedule(attempt);
    }

    private void schedule(Attempt attempt) {
        try {
            workers.execute(() -> dispatch(attempt));
        } catch (RejectedExecutionException e) {
            finish(attempt, Phase.RENDERING, failed("dispatch_rejected", e), true);
        }
    }

    private void dispatch(Attempt attempt) {
        AgentSession session = attempt.box.session;
        try {
            boolean live;
            synchronized (session.attrs()) {
                live = attempt.cancellation() == null && attempt.phase == Phase.RENDERING;
            }
            if (!live) {
                finish(attempt, Phase.RENDERING, result(Reason.CANCELLED, "cancelled"), false);
                return;
            }
            ProgramDispatcher dispatcher = dispatcherOf(attempt.box.id);
            ProgramRound round = attempt.item.round;
            if (dispatcher == null && round.whenUnclaimed() == ProgramRound.WhenUnclaimed.SKIP) {
                finish(attempt, Phase.RENDERING, result(Reason.DROPPED, "unclaimed"), false);
                return;
            }
            Rendered rendered = round.renderer().render();
            synchronized (session.attrs()) {
                live = attempt.phase == Phase.RENDERING;
                if (live) {
                    attempt.rendered = rendered;
                }
            }
            if (!live) {
                // 渲染回调迟到：结算者未接管这个返回值，由渲染线程退回。
                if (rendered != null) {
                    runQuietly(rendered.returnedCallback());
                }
                return;
            }
            if (rendered == null) {
                finish(attempt, Phase.RENDERING, result(Reason.DROPPED, "stale"), false);
                return;
            }
            HarnessInput renderedInput = attempt.rendered.input();
            if ((renderedInput.getSession() != null && renderedInput.getSession() != session)
                    || renderedInput.getProgramTicket() != null || renderedInput.isResume() || renderedInput.isHitlDecision()) {
                throw new IllegalArgumentException("Expected a fresh program input for the submitted session");
            }
            HarnessInput input = renderedInput.copyFor(session).programTicket(attempt.ticket);
            if (input.getPrincipal() == null) {
                input.principal(engine.getSessionPrincipal(session));
            }
            synchronized (session.attrs()) {
                live = attempt.phase == Phase.RENDERING && attempt.cancellation() == null && !attempt.expired();
                if (live) {
                    attempt.renewDeadline();
                    attempt.phase = Phase.OFFERED;
                }
            }
            if (!live) {
                finish(attempt, Phase.RENDERING, result(Reason.CANCELLED, "cancelled"), false);
                return;
            }
            try {
                if (dispatcher == null) {
                    InputOutcome outcome = engine.handle(input);
                    if (outcome.getKind() == InputOutcome.Kind.TASK) {
                        outcome.call();
                    }
                } else {
                    dispatcher.dispatch(input);
                }
            } catch (Throwable e) {
                // 若宿主已调用 handle，只有认领者（不是派发者）能结算本次尝试。
                finish(attempt, Phase.OFFERED,
                        failed(e instanceof RejectedExecutionException ? "dispatch_rejected" : "dispatch_failed", e), true);
            }
        } catch (Throwable e) {
            finish(attempt, Phase.RENDERING, failed("render_failed", e), false);
        }
    }

    Attempt claim(AgentSession session, Object ticket) {
        if (session == null) {
            return null;
        }
        Box box = boxes.get(session.getSessionId());
        if (box == null || box.session != session) {
            return null;
        }
        synchronized (session.attrs()) {
            Attempt attempt = box.active;
            if (attempt == null || attempt.ticket != ticket || attempt.phase != Phase.OFFERED
                    || attempt.cancellation() != null || attempt.expired()) {
                return null;
            }
            attempt.phase = Phase.CLAIMED;
            attempt.renewDeadline();
            attempt.cancelGen = SessionRuns.cancelCount(session);
            return attempt;
        }
    }

    /** 宿主在 handle 前结束派发：仅结算原会话、原票据仍处于 OFFERED 的尝试。 */
    void finishBeforeHandle(HarnessInput input, RoundResult result) {
        AgentSession session = input.getSession();
        Object ticket = input.getProgramTicket();
        if (ticket == null || session == null) {
            return;
        }
        Box box = boxes.get(session.getSessionId());
        if (box == null || box.session != session) {
            return;
        }
        Attempt attempt;
        synchronized (session.attrs()) {
            attempt = box.active;
            if (attempt == null || attempt.ticket != ticket) {
                return;
            }
        }
        // finish 在同一把锁下复查状态；若已被 handle 或取消路径接管，本次报告无效。
        finish(attempt, Phase.OFFERED, result, false);
    }

    void notAdmitted(Attempt attempt, InputOutcome outcome) {
        RejectReason reason = outcome.getRejectReason();
        boolean busy = reason == RejectReason.BUSY || reason == RejectReason.HITL_PENDING;
        String cause = reason == null ? outcome.getKind().name().toLowerCase(Locale.ROOT)
                : busy ? reason.code() : "rejected:" + reason.code();
        finish(attempt, Phase.CLAIMED, result(Reason.DROPPED, cause), busy);
    }

    void stale(Attempt attempt) {
        finish(attempt, Phase.CLAIMED, result(Reason.DROPPED, "stale"), false);
    }

    void admissionFailed(Attempt attempt, Throwable e) {
        finish(attempt, Phase.CLAIMED, failed("not_started", e), false);
    }

    private void finish(Attempt attempt, Phase expected, RoundResult result, boolean retryable) {
        Box box = attempt.box;
        synchronized (box.session.attrs()) {
            if (box.active != attempt || attempt.phase != expected) {
                return;
            }
            attempt.phase = Phase.RETURNING;
        }
        if (attempt.hold != null) {
            attempt.hold.close();
        }
        if (!attempt.started && attempt.rendered != null) {
            runQuietly(attempt.rendered.returnedCallback());
        }
        Item item = attempt.item;
        boolean retry;
        synchronized (box.session.attrs()) {
            String cancelled = attempt.cancellation();
            box.queue.removeIf(q -> q.future.isDone());
            retry = cancelled == null && retryable && item.round.whenBusy() == ProgramRound.WhenBusy.REQUEUE
                    && item.attempts < MAX_ATTEMPTS && box.queue.size() < maxQueued;
            if (cancelled != null) {
                result = new RoundResult(Reason.CANCELLED, cancelled, attempt.started, result.getFinalText(),
                        result.getTotalTokens(), result.getSucceededTools(), null);
            }
            if (retry) {
                item.retryAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50);
                box.queue.addFirst(item);
            }
            box.active = null;
            prune(box);
        }
        if (retryable && result.getReason() == Reason.FAILED) {
            LOG.warn("[Harness][program] {}: session={}, channel={}, attempt={}", result.getDropCause(),
                    box.id, item.round.channel(), item.attempts, result.getError());
        }
        if (retry) {
            if (sweepMs > 0) {
                try {
                    sweeper.schedule(() -> scheduleSweep(box), 50, TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException ignored) {
                    // 关闭路径已接管收尾。
                }
            }
        } else {
            item.future.complete(result);
            // 在销毁/中断之后允许新投递，不在旧尝试上继续派发。
            if (result.getReason() != Reason.CANCELLED || attempt.cancelled == null) {
                pump(box.session);
            }
        }
    }

    private void sweep() {
        for (Box box : boxes.values()) {
            // 定时线程先做廉价判断，只把确实要处理的会话交给工作池：每周期给所有会话各提交一次扫描会形成
            // 突发，把工作池长期撑在十几个线程（P6 长稳：4 引擎约 55 个）。回调与 pump 仍在工作池执行。
            if (needsSweep(box)) {
                scheduleSweep(box);
            }
        }
    }

    private boolean needsSweep(Box box) {
        synchronized (box.session.attrs()) {
            Attempt attempt = box.active;
            if (attempt == null) {
                return box.queue.isEmpty() == false; // 排队中、没有在途：需要 pump（含 REQUEUE 的延时重试）
            }
            if (attempt.phase == Phase.EXECUTING || attempt.phase == Phase.RETURNING) {
                return false;
            }
            return attempt.cancellation() != null || attempt.expired()
                    || (attempt.hold != null && !attempt.hold.getAsBoolean());
        }
    }

    private void scheduleSweep(Box box) {
        // 每个 Box 至多一个巡检任务；返回回调或 future continuation 不占用定时线程。
        if (!box.sweepScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            sweepWorkers.execute(() -> {
                try {
                    sweep(box);
                } catch (Throwable e) {
                    LOG.warn("[Harness][program] sweep failed: session={}", box.id, e);
                } finally {
                    box.sweepScheduled.set(false);
                }
            });
        } catch (RejectedExecutionException ignored) {
            box.sweepScheduled.set(false); // 关闭路径接管
        }
    }

    private void sweep(Box box) {
        Attempt attempt;
        Phase expired = null;
        synchronized (box.session.attrs()) {
            attempt = box.active;
            if (attempt != null && attempt.phase != Phase.EXECUTING && attempt.phase != Phase.RETURNING) {
                boolean timeout = attempt.expired();
                boolean invalidHold = attempt.hold != null && !attempt.hold.getAsBoolean();
                if (attempt.cancellation() != null || timeout || invalidHold) {
                    expired = attempt.phase;
                }
            }
        }
        if (expired == Phase.OFFERED) {
            finish(attempt, expired, failed("dispatch_timeout", null), true);
        } else if (expired != null) {
            finish(attempt, expired, result(Reason.CANCELLED, expired == Phase.RENDERING ? "render_timeout"
                    : expired == Phase.CLAIMED ? "admission_timeout" : "admission_expired"), false);
        }
        pump(box.session);
    }

    boolean hasWork() {
        return !boxes.isEmpty();
    }

    boolean hasWork(AgentSession session) {
        Box box = boxes.get(session.getSessionId());
        return box != null && box.session == session;
    }

    void cancelPending(AgentSession session, String cause, boolean stopRunning) {
        Box box = boxes.get(session.getSessionId());
        if (box != null && box.session == session) {
            cancel(box, cause, stopRunning, false);
        }
    }

    void remove(String id) {
        removed.add(id);
        Box box = boxes.get(id);
        if (box != null) {
            cancel(box, "removed", true, true);
        }
    }

    void close() {
        sweeper.shutdownNow();
        workers.shutdown();
        sweepWorkers.shutdown();
        dispatchers.clear();

        // 关闭不再接收新条目。少量临时 worker 共享已有会话的迭代器，不向饱和的巡检池逐会话投任务。
        // 回调在迭代器锁外执行：单个回调阻塞不会拖住其他会话，也不会因任务队列满而丢掉结算。
        int concurrency = Math.min(4, boxes.size());
        if (concurrency == 0) {
            return;
        }
        Iterator<Box> remaining = boxes.values().iterator();
        for (int i = 0; i < concurrency; i++) {
            daemon(() -> {
                while (true) {
                    Box box;
                    synchronized (remaining) {
                        if (!remaining.hasNext()) {
                            return;
                        }
                        box = remaining.next();
                    }
                    try {
                        cancel(box, "closed", true, true);
                    } catch (Throwable e) {
                        LOG.warn("[Harness][program] shutdown cancellation failed: session={}", box.id, e);
                    }
                }
            }, "program-close").start();
        }
    }

    private void cancel(Box box, String cause, boolean stopRunning, boolean disposeRun) {
        List<Item> pending;
        Attempt attempt;
        Phase settle = null;
        Disposable run = null;
        synchronized (box.session.attrs()) {
            pending = new ArrayList<>(box.queue);
            box.queue.clear();
            attempt = box.active;
            if (attempt != null && (attempt.phase != Phase.EXECUTING || stopRunning)) {
                attempt.cancelled = cause;
                if (attempt.phase == Phase.OFFERED || attempt.phase == Phase.READY
                        || (disposeRun && (attempt.phase == Phase.RENDERING || attempt.phase == Phase.CLAIMED))) {
                    settle = attempt.phase;
                } else if (disposeRun && attempt.phase == Phase.EXECUTING) {
                    run = attempt.run;
                }
            }
            prune(box);
        }
        if (run != null) {
            run.dispose();
        }
        if (settle != null) {
            finish(attempt, settle, result(Reason.CANCELLED, cause), false);
        }
        for (Item item : pending) {
            item.future.complete(result(Reason.CANCELLED, cause));
        }
    }

    private void prune(Box box) {
        if (box.active == null && box.queue.isEmpty()) {
            boxes.remove(box.id, box);
        }
    }

    String unavailable(String id) {
        return engine.isClosed() ? "closed" : removed.contains(id) ? "removed" : null;
    }

    private static CompletableFuture<RoundResult> done(Reason reason, String cause) {
        return CompletableFuture.completedFuture(result(reason, cause));
    }

    static RoundResult result(Reason reason, String cause) {
        return new RoundResult(reason, cause, false, null, 0, Collections.emptyList(), null);
    }

    static RoundResult failed(String cause, Throwable e) {
        return new RoundResult(Reason.FAILED, cause, false, null, 0, Collections.emptyList(), e);
    }

    private static void runQuietly(Runnable callback) {
        if (callback != null) {
            try {
                callback.run();
            } catch (Throwable e) {
                LOG.warn("[Harness][program] callback failed", e);
            }
        }
    }
}
