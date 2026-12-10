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

import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.lang.Nullable;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 一次委派调用（task / task_start）的生命周期状态：唯一的状态归属，全部状态转换都在本对象的锁里完成。
 *
 * <p>要回答的只有一个问题：启动、停止、正常结束三者谁先发生。三条路并发到达——worker（或调用线程）启动子代理、
 * 收到结束事件；task_stop、轮次结束、父会话被停止（联动句柄）要求停止。约定：</p>
 * <ul>
 *   <li><b>启动与停止互斥</b>：要么启动后被停止看到（去停它），要么停止后不再启动，不会两边都落空；</li>
 *   <li><b>结论只定一次</b>：按停止冻结（{@code freeze}）后，worker 迟到的结论不再覆盖——
 *       返回给模型的、写进索引与子会话的、结束事件上标的三者同一口径；</li>
 *   <li><b>已正常结束的不改判</b>：子代理先正常结束（且当时没被停止），之后再要求停止，按它的真实结果报，
 *       停止方等它收尾（{@link #stop} 返回 false）。</li>
 * </ul>
 *
 * <pre>
 * PENDING ──start──► STARTED ──settle──► SETTLED
 *    │                  │                   │
 *  requestStop        requestStop          requestStop：只记下，不停（等真实结果）
 *  （不再启动）       （返回子会话，去停它）
 * </pre>
 *
 * <p>「父会话被停止」的另外两个来源（父流已取消、父会话取消代数推进）不归本对象：由调用方以
 * {@code parentStopped} 传入，与本对象的停止请求在同一把锁里一起判定。</p>
 *
 * @author noear
 * @since 4.3.0
 */
final class TaskRunState {
    enum Phase {
        /** 还没启动子代理（排队中、或已被 worker 取走但还没建流） */
        PENDING,
        /** 子代理的流已建好（子会话已登记） */
        STARTED,
        /** 子代理已正常结束、且当时未被停止：结果按子代理的结论报 */
        SETTLED
    }

    /** 不可变的结果快照 */
    static final class End {
        final String status;
        final String failureKind;

        End(String status, String failureKind) {
            this.status = status;
            this.failureKind = failureKind;
        }
    }

    private Phase phase = Phase.PENDING;
    /** 已要求停止（task_stop、轮次结束、父会话被停止经联动句柄）：未启动的不再启动 */
    private volatile boolean stopRequested;
    /** 子代理已在其上跑起来的子会话（{@link Phase#STARTED} 起非空） */
    private volatile AgentSession startedSession;
    /** 本次调用的结果（null = 还没定） */
    private volatile String endStatus;
    private volatile String endFailureKind;
    /** 结果已按停止冻结 */
    private boolean frozen;

    /**
     * 没被停止就执行启动动作并进入 {@link Phase#STARTED}；判定与启动在同一把锁里。
     *
     * @param parentStopped 父会话其它来源的停止判定（父流已取消、取消代数推进）
     * @param starter       启动动作（建子会话、建流），返回子会话；抛异常则保持 {@link Phase#PENDING}
     * @return false = 已被停止，没有启动
     */
    synchronized boolean start(BooleanSupplier parentStopped, Supplier<AgentSession> starter) {
        if (stopRequested || parentStopped.getAsBoolean()) {
            return false;
        }
        AgentSession session = starter.get();
        startedSession = session;
        phase = Phase.STARTED;
        return true;
    }

    /**
     * 要求停止（联动句柄触发）：记下停止请求；已启动且未正常结束的，返回要停的子会话。
     *
     * @return 要取消的子会话；null = 还没启动（之后不再启动）或已正常结束（等它的真实结果）
     */
    synchronized @Nullable AgentSession requestStop() {
        stopRequested = true;
        return phase == Phase.SETTLED ? null : startedSession;
    }

    /**
     * 按 {@code kind} 停止并冻结结果（task_stop、轮次结束）。已正常结束的不冻结，调用方等它的真实结果。
     *
     * @return true = 已冻结为停止；false = 已正常结束
     */
    synchronized boolean stop(String failureStatus, String kind) {
        if (phase == Phase.SETTLED) {
            return false;
        }
        end(failureStatus, kind, true);
        return true;
    }

    /**
     * 收到子代理的结束事件时定下口径，只定一次。
     *
     * @param parentStopped 父会话其它来源的停止判定
     * @return true = 已被停止（本次按停止报失败）；false = 正常结束（或此前已定过）
     */
    synchronized boolean settle(BooleanSupplier parentStopped) {
        if (phase == Phase.SETTLED) {
            return false;
        }
        if (frozen || stopRequested || parentStopped.getAsBoolean()) {
            return true;
        }
        phase = Phase.SETTLED;
        return false;
    }

    /**
     * 记下本次调用的结果。已冻结的不再改。
     *
     * @param freeze 停止时调用：以返回给模型的结果为准，冻结后不再改
     */
    synchronized void end(String status, @Nullable String failureKind, boolean freeze) {
        if (frozen) {
            return;
        }
        this.endStatus = status;
        this.endFailureKind = failureKind;
        this.frozen = freeze;
    }

    /** 还没有结果时定为给定结果并冻结（给没启动过的任务补状态；已有结果的不动） */
    synchronized void endIfOpen(String status, @Nullable String failureKind) {
        if (endStatus == null) {
            end(status, failureKind, true);
        }
    }

    /** 停止类型：已按停止冻结的取冻结的那个（如 task_stop 为 cancelled），否则取 {@code fallback} */
    synchronized String stopKindOr(Supplier<String> fallback) {
        return (frozen && endFailureKind != null) ? endFailureKind : fallback.get();
    }

    /** 结果的一致快照（状态与失败类型同一时刻读） */
    synchronized End end() {
        return new End(endStatus, endFailureKind);
    }

    synchronized Phase phase() {
        return phase;
    }

    boolean isStopRequested() {
        return stopRequested;
    }

    @Nullable AgentSession startedSession() {
        return startedSession;
    }

    @Nullable String endStatus() {
        return endStatus;
    }

    @Nullable String endFailureKind() {
        return endFailureKind;
    }
}
