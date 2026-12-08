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
package org.noear.solon.ai.harness.extension.memory;

import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.AgentSystemPrompt;
import org.noear.solon.ai.agent.react.ReActAgent;
import org.noear.solon.ai.agent.react.ReActInterceptor;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.ReActOptionsAmend;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.agent.session.SessionRuns;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.ModelOptionsAmend;
import org.noear.solon.ai.chat.CacheControl;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.talent.Talent;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.scope.ScopeGuardInterceptor;
import org.noear.solon.core.util.Assert;
import org.noear.solon.core.util.RankEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 后台记忆提取的执行（一个引擎一份；与 ZCode {@code project-memory-extraction.ts} / {@code project-memory-agent.ts} 同一做法）
 *
 * <p>提取不另起一个子代理，而是<b>接着主会话的上下文问一句</b>：用主代理、按本轮的配置（模型、语言、系统提示词、才能、
 * 工具、工具上下文、作用域）再发一次请求，消息是本轮结束时主代理的工作记忆（深拷贝）加一条提取指令。
 * 这样请求前缀与主会话最后一次请求基本一致，能命中提示词缓存，模型也看得到完整前文。</p>
 *
 * <ul>
 *   <li>工具清单与主会话相同（保持前缀一致），执行时由 {@link MemoryExtractGuard} 把读写限定在记忆目录，其它一律拒绝；</li>
 *   <li>在临时会话里跑，不写进主会话；回合上限 {@link MemoryExtension#getExtractMaxTurns()}；</li>
 *   <li>记忆拦截器认出提取运行后不公告、不再调度（不会自己触发自己）；</li>
 *   <li>取消（会话删除、引擎关闭）经 {@link SessionRuns#cancelAll} 中止正在进行的那次。</li>
 * </ul>
 *
 * @author noear
 * @since 4.3.0
 */
final class MemoryExtractor {
    private static final Logger LOG = LoggerFactory.getLogger(MemoryExtractor.class);

    /** 提取守卫的位次：作用域守卫之后、人工审批之前（预填的拒绝结果审批不会再拦） */
    static final int GUARD_INDEX = ScopeGuardInterceptor.INDEX + 100;

    private final MemoryExtension memory;
    private final HarnessEngine engine;
    private final MemoryExtraction extraction;
    /** 正在提取的会话 → 临时会话（取消用） */
    private final Map<String, AgentSession> active = new ConcurrentHashMap<>();

    private volatile ExecutorService executor;
    private volatile MemoryExtractionScheduler<Turn> scheduler;
    private volatile boolean closed;

    MemoryExtractor(MemoryExtension memory, HarnessEngine engine) {
        this.memory = memory;
        this.engine = engine;
        this.extraction = new MemoryExtraction(memory.getStore());
    }

    /**
     * 一轮结束时的上下文快照：主代理的工作记忆（深拷贝）与本轮生效的请求配置
     */
    static final class Turn {
        final List<ChatMessage> messages;
        final Locale locale;
        private final ChatModel chatModel;
        private final AgentSystemPrompt<ReActTrace> systemPrompt;
        private final List<RankEntity<Talent>> talents;
        private final List<FunctionTool> tools;
        private final Map<String, Object> toolContext;
        private final Map<String, Object> modelOptions;
        private final CacheControl cacheControl;
        private final Map<String, Object> attrs;

        private Turn(ReActTrace trace) {
            this.messages = deepCopy(trace.getWorkingMemory().getMessages());

            ReActOptions o = trace.getOptions();
            ModelOptionsAmend<?, ReActInterceptor> mo = o.getModelOptions();
            this.locale = o.getLocale();
            this.chatModel = o.getChatModel();
            this.systemPrompt = o.getSystemPrompt();
            this.talents = new ArrayList<>(mo.talents());
            this.tools = new ArrayList<>(mo.tools());
            this.toolContext = new LinkedHashMap<>(mo.toolContext());
            this.modelOptions = new LinkedHashMap<>(mo.options());
            this.cacheControl = mo.cacheControl();
            this.attrs = new LinkedHashMap<>(o.getAttrs());
        }

        static Turn capture(ReActTrace trace) {
            return new Turn(trace);
        }

        /** 按本轮的配置装配请求（拦截器不复制：主代理自带的已在，本轮请求级的有副作用） */
        void applyTo(ReActOptionsAmend o) {
            if (chatModel != null) {
                o.chatModel(chatModel);
            }
            o.locale(locale);
            if (systemPrompt != null) {
                o.systemPrompt(systemPrompt);
            }
            o.talentAdd(talents);
            o.toolAdd(tools);
            o.toolContextPut(toolContext);
            o.optionSet(modelOptions);
            if (cacheControl != null) {
                o.cacheControl(cacheControl);
            }
            for (Map.Entry<String, Object> e : attrs.entrySet()) {
                o.attrPut(e.getKey(), e.getValue());
            }
        }

        /** 深拷贝：提取运行会改消息元数据（运行标识等），不能动主会话的消息 */
        private static List<ChatMessage> deepCopy(List<ChatMessage> messages) {
            List<ChatMessage> out = new ArrayList<>(messages.size());
            for (ChatMessage m : messages) {
                out.add(ChatMessage.fromJson(ChatMessage.toJson(m, false)));
            }
            return out;
        }
    }

    /**
     * 一轮结束：交给调度（本轮已直接写过记忆时只推进游标；没有像样的发言、也没有待处理的，什么都不做）
     */
    void onTurnEnd(ReActTrace trace, List<ChatMessage> fresh, boolean memoryWritten) {
        if (closed) {
            return;
        }
        String sessionId = trace.getSession().getSessionId();
        if (memoryWritten) {
            schedulerOf().schedule(sessionId, null, 0, false, true);
            return;
        }
        boolean prose = MemoryExtraction.hasUserProse(fresh);
        if (prose == false && isBusy(sessionId) == false) {
            return; // 与「调度后判定跳过」等价，省一次上下文拷贝
        }
        schedulerOf().schedule(sessionId, Turn.capture(trace), MemoryExtraction.countVisible(fresh), prose, false);
    }

    private MemoryExtractionScheduler<Turn> schedulerOf() {
        MemoryExtractionScheduler<Turn> s = scheduler;
        if (s == null) {
            synchronized (this) {
                if (scheduler == null) {
                    executor = newExecutor();
                    scheduler = new MemoryExtractionScheduler<>(executor, this::extract);
                }
                s = scheduler;
            }
        }
        return s;
    }

    private static ExecutorService newExecutor() {
        AtomicInteger seq = new AtomicInteger();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "harness-memory-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /**
     * 提取请求的消息：本轮上下文 + 提取指令（「上面最近约 N 条」，N 不超过上下文里的对话条数）
     */
    Prompt promptOf(Turn turn, int messageCount) {
        int n = Math.min(messageCount, MemoryExtraction.countVisible(turn.messages));
        List<ChatMessage> messages = new ArrayList<>(turn.messages);
        messages.add(ChatMessage.ofUser(extraction.buildPrompt(n, turn.locale)));
        return Prompt.of(messages);
    }

    /**
     * 执行一次提取（同步；在后台线程里调用）
     */
    void extract(String sessionId, Turn turn, int messageCount) throws Exception {
        ReActAgent agent = engine.getMainAgent();
        AgentSession session = InMemoryAgentSession.of(MemoryExtension.EXTRACT_AGENT + ":" + sessionId);
        String model = memory.getExtractModel();

        active.put(sessionId, session);
        try {
            agent.prompt(promptOf(turn, messageCount))
                    .session(session)
                    .options(o -> {
                        turn.applyTo(o);
                        if (Assert.isNotEmpty(model)) {
                            ChatModel chatModel = engine.getChatModelOrDefault(model);
                            if (chatModel != null) {
                                o.chatModel(chatModel);
                            }
                        }
                        o.maxTurns(memory.getExtractMaxTurns());
                        o.attrPut(MemoryInterceptor.ATTR_EXTRACTING, Boolean.TRUE);
                        o.interceptorAdd(new MemoryExtractGuard(extraction), GUARD_INDEX);
                    })
                    .call();
        } catch (Exception e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        } finally {
            active.remove(sessionId, session);
        }

        memory.notifyChanged();
        if (LOG.isDebugEnabled()) {
            LOG.debug("Memory extraction done (session {}, ~{} messages)", sessionId, messageCount);
        }
    }

    boolean isBusy(String sessionId) {
        MemoryExtractionScheduler<Turn> s = scheduler;
        return s != null && s.isBusy(sessionId);
    }

    boolean isRunning() {
        MemoryExtractionScheduler<Turn> s = scheduler;
        return s != null && s.isRunning();
    }

    /** 取消某会话：丢弃待处理，并中止正在进行的那次 */
    void cancel(String sessionId) {
        if (sessionId == null) {
            return;
        }
        MemoryExtractionScheduler<Turn> s = scheduler;
        if (s != null) {
            s.cancel(sessionId);
        }
        AgentSession running = active.get(sessionId);
        if (running != null) {
            SessionRuns.cancelAll(running);
        }
    }

    void close() {
        closed = true;
        MemoryExtractionScheduler<Turn> s = scheduler;
        if (s != null) {
            s.close();
        }
        for (AgentSession running : new ArrayList<>(active.values())) {
            SessionRuns.cancelAll(running);
        }
        ExecutorService e = executor;
        if (e != null) {
            e.shutdownNow();
        }
    }
}
