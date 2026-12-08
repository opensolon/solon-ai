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

import org.noear.solon.ai.chat.message.ChatMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 每轮结束后的后台记忆提取调度（参照 ZCode：游标 + 同一会话只跑一个 + 积压合并）
 *
 * <ul>
 *   <li><b>游标</b>：每轮只交来本轮新增的消息，追加进该会话的积压；提取成功或判定无需提取后清空积压（即推进游标）；
 *   失败时积压保留，下一轮连同新消息一起重试（积压有上限，超出丢最旧的）。</li>
 *   <li><b>跳过</b>：本轮主代理已直接写过记忆（清空积压，视为已处理）；积压里没有像样的用户发言。</li>
 *   <li><b>并发</b>：同一会话同时只跑一个；运行期间新交来的消息并入积压，跑完接着处理一次（多次合并为一次）。</li>
 * </ul>
 *
 * @author noear
 * @since 4.3.0
 */
class MemoryExtractionScheduler {
    private static final Logger LOG = LoggerFactory.getLogger(MemoryExtractionScheduler.class);

    /** 单个会话积压消息上限 */
    static final int MAX_PENDING = 400;

    /**
     * 提取执行器（同步执行，返回即完成）
     */
    @FunctionalInterface
    public interface Extractor {
        /**
         * @param sessionId 会话
         * @param messages  要提取的对话（只含尚未处理过的消息）
         * @throws Exception 失败时积压保留，下一轮重试
         */
        void extract(String sessionId, List<ChatMessage> messages) throws Exception;
    }

    private final Executor executor;
    private final Extractor extractor;
    private final Map<String, State> states = new ConcurrentHashMap<>();
    private volatile boolean closed;

    /**
     * @param executor  后台线程
     * @param extractor 提取执行器
     */
    public MemoryExtractionScheduler(Executor executor, Extractor extractor) {
        this.executor = executor;
        this.extractor = extractor;
    }

    private static final class State {
        final List<ChatMessage> pending = new ArrayList<>();
        boolean running;
        boolean cancelled;
    }

    /**
     * 交来一轮结束后的新消息
     *
     * @param sessionId     会话
     * @param newMessages   本轮新增的消息
     * @param memoryWritten 本轮主代理是否已直接写过记忆（是则视为已处理，清空积压）
     */
    public void schedule(String sessionId, List<ChatMessage> newMessages, boolean memoryWritten) {
        if (closed || sessionId == null) {
            return;
        }
        State state = states.computeIfAbsent(sessionId, k -> new State());
        boolean start;
        synchronized (state) {
            if (memoryWritten) {
                state.pending.clear();
                return;
            }
            if (newMessages != null) {
                state.pending.addAll(newMessages);
                trim(state.pending);
            }
            start = !state.running && !state.pending.isEmpty();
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

    private void drain(String sessionId, State state) {
        while (true) {
            List<ChatMessage> batch;
            synchronized (state) {
                if (closed || state.cancelled || state.pending.isEmpty()) {
                    state.running = false;
                    return;
                }
                batch = new ArrayList<>(state.pending);
                state.pending.clear();
            }

            if (!MemoryTranscript.hasUserProse(batch)) {
                continue; // 没有像样的用户发言：跳过（游标推进）
            }

            try {
                extractor.extract(sessionId, batch);
            } catch (Throwable e) {
                LOG.warn("Memory extraction failed (session {}): {}", sessionId, e.getMessage());
                synchronized (state) {
                    // 失败：放回积压前部，等下一轮再试（不在这里循环重试）
                    state.pending.addAll(0, batch);
                    trim(state.pending);
                    state.running = false;
                }
                return;
            }
        }
    }

    private static void trim(List<ChatMessage> pending) {
        int over = pending.size() - MAX_PENDING;
        if (over > 0) {
            pending.subList(0, over).clear();
        }
    }

    /** 是否有会话在提取或有积压 */
    public boolean isBusy(String sessionId) {
        State state = states.get(sessionId);
        if (state == null) {
            return false;
        }
        synchronized (state) {
            return state.running || !state.pending.isEmpty();
        }
    }

    /** 是否有提取正在执行（不含失败后留待下一轮的积压） */
    public boolean isRunning() {
        for (State state : states.values()) {
            synchronized (state) {
                if (state.running) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 取消某会话（丢弃积压；正在跑的那次跑完后不再继续） */
    public void cancel(String sessionId) {
        State state = states.remove(sessionId);
        if (state != null) {
            synchronized (state) {
                state.cancelled = true;
                state.pending.clear();
            }
        }
    }

    /** 关闭：不再接收，丢弃全部积压 */
    public void close() {
        closed = true;
        for (String id : new ArrayList<>(states.keySet())) {
            cancel(id);
        }
    }
}
