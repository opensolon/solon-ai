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

import org.noear.solon.ai.agent.react.ReActAgent;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.agent.AgentDefinition;
import org.noear.solon.ai.harness.extension.memory.i18n.MemoryI18n;
import org.noear.solon.ai.harness.extension.memory.i18n.MemoryI18nKeys;
import org.noear.solon.ai.i18n.AiI18n;
import org.noear.solon.core.util.Assert;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 后台记忆提取的执行（一个引擎一份）：调度器 + 后台线程 + 受限子代理（参照 ZCode 的 memory-agent-loop）
 *
 * <p>子代理在代码里定义（{@link MemoryExtension#EXTRACT_AGENT}，不进代理目录）：工具只有 {@link MemoryExtraction#TOOLS}，
 * 再由 {@link MemoryExtractGuard} 把读写限定在记忆目录；挂记忆才能（规则 + 索引），不挂拦截器。</p>
 *
 * @author noear
 * @since 4.3.0
 */
final class MemoryExtractor {
    private static final Logger LOG = LoggerFactory.getLogger(MemoryExtractor.class);

    private final MemoryExtension memory;
    private final HarnessEngine engine;
    private final MemoryExtraction extraction;

    private volatile ExecutorService executor;
    private volatile MemoryExtractionScheduler scheduler;
    private volatile boolean closed;

    MemoryExtractor(MemoryExtension memory, HarnessEngine engine) {
        this.memory = memory;
        this.engine = engine;
        this.extraction = new MemoryExtraction(memory.getStore());
    }

    void schedule(String sessionId, List<ChatMessage> newMessages, boolean memoryWritten) {
        if (closed) {
            return;
        }
        schedulerOf().schedule(sessionId, newMessages, memoryWritten);
    }

    private MemoryExtractionScheduler schedulerOf() {
        MemoryExtractionScheduler s = scheduler;
        if (s == null) {
            synchronized (this) {
                if (scheduler == null) {
                    executor = newExecutor();
                    scheduler = new MemoryExtractionScheduler(executor, this::extract);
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
     * 提取代理的定义（每次按语言现建：系统提示词随语言）
     */
    static AgentDefinition definitionOf(Locale locale) {
        return AgentDefinition.builder()
                .name(MemoryExtension.EXTRACT_AGENT)
                .hidden(true)
                .toolsAdd(MemoryExtraction.TOOLS)
                .systemPrompt(MemoryI18n.get(locale, MemoryI18nKeys.MEMORY_EXTRACT_SYSTEM))
                .build();
    }

    /**
     * 执行一次提取（同步；在后台线程里调用）
     */
    void extract(String sessionId, List<ChatMessage> messages) throws Exception {
        Locale locale = engine.getLocale() == null ? AiI18n.getDefaultLocale() : engine.getLocale();
        String model = memory.getExtractModel();

        ReActAgent.Builder builder = engine.getAgentBuilder(definitionOf(locale), Assert.isEmpty(model) ? null : model);
        builder.maxTurns(memory.getExtractMaxTurns());
        builder.defaultTalentAdd(memory.getTalent());
        ReActAgent agent = builder.build();

        String text = extraction.buildPrompt(messages, locale);

        try {
            agent.prompt(Prompt.of(text))
                    .session(InMemoryAgentSession.of(MemoryExtension.EXTRACT_AGENT + ":" + sessionId))
                    .options(o -> {
                        o.locale(locale);
                        o.interceptorAdd(new MemoryExtractGuard(extraction));
                        if (Assert.isNotEmpty(engine.getWorkspace())) {
                            o.toolContextPut(HarnessEngine.ATTR_CWD, engine.getWorkspace());
                        }
                    })
                    .call();
        } catch (Exception e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }

        memory.notifyChanged();
        if (LOG.isDebugEnabled()) {
            LOG.debug("Memory extraction done (session {}, {} messages)", sessionId, messages.size());
        }
    }

    boolean isBusy(String sessionId) {
        MemoryExtractionScheduler s = scheduler;
        return s != null && s.isBusy(sessionId);
    }

    boolean isRunning() {
        MemoryExtractionScheduler s = scheduler;
        return s != null && s.isRunning();
    }

    void cancel(String sessionId) {
        MemoryExtractionScheduler s = scheduler;
        if (s != null && sessionId != null) {
            s.cancel(sessionId);
        }
    }

    void close() {
        closed = true;
        MemoryExtractionScheduler s = scheduler;
        if (s != null) {
            s.close();
        }
        ExecutorService e = executor;
        if (e != null) {
            e.shutdownNow();
        }
    }
}
