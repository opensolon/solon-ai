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
package org.noear.solon.ai.harness.extension.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 每轮结束后的后台记忆提取调度（与 ZCode {@code memory/extraction.ts} 同一机制）
 *
 * <ul>
 *   <li><b>快照</b>：每轮交来「到本轮为止的上下文快照」与本轮新消息数；快照本身是完整上下文，所以运行期间
 *   只留最新一份（旧的丢掉也不会漏消息），新消息数累加，作为提示词里的「最近约 N 条」。</li>
 *   <li><b>游标</b>：提取成功或判定无需提取后清零累计（即推进游标）；失败时不推进，下一次连同新消息一起处理。</li>
 *   <li><b>跳过</b>：本轮主代理已直接写过记忆（清零，视为已处理）；累计的新消息里没有像样的用户发言。</li>
 *   <li><b>并发</b>：同一会话同时只跑一个；运行期间交来的新快照跑完接着处理一次（多次合并为一次）。
 *   失败后若期间又来了新快照，也接着处理（与 ZCode 一致），否则等下一轮。</li>
 * </ul>
 *
 * @param <T> 快照类型
 * @author noear
 * @since 4.3.0
 */
class MemoryExtractionScheduler<T> {
    private static final Logger LOG = LoggerFactory.getLogger(MemoryExtractionScheduler.class);

    /**
     * 提取执行器（同步执行，返回即完成）
     */
    @FunctionalInterface
    interface Extractor<T> {
        /**
         * @param sessionId    会话
         * @param snapshot     最新的上下文快照
         * @param messageCount 尚未处理的新消息数（提示词里的「最近约 N 条」）
         * @throws Exception 失败时不推进游标，下一次连同新消息一起处理
         */
        void extract(String sessionId, T snapshot, int messageCount) throws Exception;
    }

    private final Executor executor;
    private final Extractor<T> extractor;
    private final Map<String, State<T>> states = new ConcurrentHashMap<>();
    private volatile boolean closed;

    MemoryExtractionScheduler(Executor executor, Extractor<T> extractor) {
        this.executor = executor;
        this.extractor = extractor;
    }

    private static final class State<T> {
        /** 最新快照（null 表示没有待处理的） */
        T latest;
        /** 游标之后的新消息数 */
        int count;
        /** 游标之后是否有像样的用户发言 */
        boolean prose;
        boolean running;
        boolean cancelled;
    }

    /**
     * 交来一轮结束后的快照
     *
     * @param sessionId     会话
     * @param snapshot      到本轮为止的上下文快照（memoryWritten 时可为 null）
     * @param newCount      本轮新消息数
     * @param hasProse      本轮是否有像样的用户发言
     * @param memoryWritten 本轮主代理是否已直接写过记忆（是则视为已处理）
     */
    void schedule(String sessionId, T snapshot, int newCount, boolean hasProse, boolean memoryWritten) {
        if (closed || sessionId == null) {
            return;
        }
        State<T> state = states.computeIfAbsent(sessionId, k -> new State<>());
        boolean start;
        synchronized (state) {
            if (memoryWritten) {
                state.latest = null;
                state.count = 0;
                state.prose = false;
                return;
            }
            if (snapshot == null) {
                return;
            }
            state.latest = snapshot;
            state.count += Math.max(0, newCount);
            state.prose |= hasProse;
            start = !state.running;
            if (start) {
                state.running = true;
            }
        }
        if (start) {
            try {
                executor.execute(() -> drain(sessionId, state));
            } catch (RejectedExecutionException e) {
                synchronized (state) {
                    state.running = false;
                }
                LOG.warn("Memory extraction rejected: {}", e.getMessage());
            }
        }
    }

    private void drain(String sessionId, State<T> state) {
        while (true) {
            T snapshot;
            int count;
            synchronized (state) {
                if (closed || state.cancelled || state.latest == null) {
                    state.running = false;
                    return;
                }
                snapshot = state.latest;
                count = state.count;
                boolean prose = state.prose;
                state.latest = null;
                state.count = 0;
                state.prose = false;
                if (!prose) {
                    continue; // 没有像样的用户发言：跳过（游标推进）
                }
            }

            try {
                extractor.extract(sessionId, snapshot, count);
            } catch (Throwable e) {
                LOG.warn("Memory extraction failed (session {}): {}", sessionId, e.getMessage());
                synchronized (state) {
                    // 失败不推进游标：计数与发言标记还回去；期间来了更新的快照就用新的，否则留着这份
                    state.count += count;
                    state.prose = true;
                    if (state.latest == null) {
                        state.running = false;
                        state.latest = snapshot;
                        return; // 等下一轮再试（不在这里空转重试）
                    }
                }
            }
        }
    }

    /** 某会话是否有提取在跑或有待处理的快照 */
    boolean isBusy(String sessionId) {
        State<T> state = states.get(sessionId);
        if (state == null) {
            return false;
        }
        synchronized (state) {
            return state.running || state.latest != null;
        }
    }

    /** 是否有提取正在执行（不含失败后留待下一轮的） */
    boolean isRunning() {
        for (State<T> state : states.values()) {
            synchronized (state) {
                if (state.running) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 取消某会话（丢弃待处理；正在跑的那次由调用方中止，跑完后不再继续） */
    void cancel(String sessionId) {
        State<T> state = states.remove(sessionId);
        if (state != null) {
            synchronized (state) {
                state.cancelled = true;
                state.latest = null;
                state.count = 0;
            }
        }
    }

    /** 关闭：不再接收，丢弃全部待处理 */
    void close() {
        closed = true;
        for (String id : new ArrayList<>(states.keySet())) {
            cancel(id);
        }
    }
}
