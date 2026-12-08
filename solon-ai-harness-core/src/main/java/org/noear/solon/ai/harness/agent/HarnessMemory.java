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
package org.noear.solon.ai.harness.agent;

import org.noear.solon.ai.agent.react.ReActAgent;
import org.noear.solon.ai.agent.react.ReActInterceptor;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.i18n.AiI18n;
import org.noear.solon.ai.talents.memory.MemoryTalent;
import org.noear.solon.ai.talents.memory.extract.MemoryExtraction;
import org.noear.solon.ai.talents.memory.extract.MemoryExtractionScheduler;
import org.noear.solon.core.util.Assert;
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 引擎的记忆运行时（文件型记忆，参照 ZCode）：才能 + 拦截器 + 每轮结束后的后台提取
 *
 * <ul>
 *   <li>{@link #getTalent()}：只出指令（规则 + 各作用域 {@code MEMORY.md} 索引），读写记忆用通用文件工具；</li>
 *   <li>{@link #getInterceptor(boolean)}：运行中途索引在后台有变化时追加一条更新消息；主代理的那一份还会在每轮结束后调度后台提取；</li>
 *   <li>后台提取（缺省关）：用内置隐藏代理 {@link #EXTRACT_AGENT}，只依据本轮新消息更新记忆，读写都只限记忆目录。</li>
 * </ul>
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
public final class HarnessMemory {
    private static final Logger LOG = LoggerFactory.getLogger(HarnessMemory.class);

    /** 后台提取用的内置代理名（隐藏，不出现在可委派清单里） */
    public static final String EXTRACT_AGENT = "memory-extract";

    private final HarnessEngine engine;
    private final MemoryTalent talent;
    private final MemoryExtraction extraction;
    private final MemoryInterceptor mainInterceptor;
    private final MemoryInterceptor subInterceptor;
    /** 记忆被后台改动的代数（提取完成或宿主通知时递增；拦截器据此决定是否重读索引） */
    private final AtomicLong generation = new AtomicLong();

    private volatile ExecutorService executor;
    private volatile MemoryExtractionScheduler scheduler;
    private volatile boolean closed;

    public HarnessMemory(HarnessEngine engine, MemoryTalent talent) {
        this.engine = engine;
        this.talent = talent;
        this.extraction = new MemoryExtraction(talent.getStore());
        this.mainInterceptor = new MemoryInterceptor(this, true);
        this.subInterceptor = new MemoryInterceptor(this, false);
    }

    public MemoryTalent getTalent() {
        return talent;
    }

    /**
     * 与才能成对挂到代理上的拦截器
     *
     * @param main 是否主代理（只有主代理的轮次结束后会调度后台提取）
     */
    public ReActInterceptor getInterceptor(boolean main) {
        return main ? mainInterceptor : subInterceptor;
    }

    HarnessEngine getEngine() {
        return engine;
    }

    long getGeneration() {
        return generation.get();
    }

    /**
     * 宿主在外部改了记忆（如管理面板增删改）后调用：运行中的会话会在下一步收到索引更新
     */
    public void notifyChanged() {
        generation.incrementAndGet();
    }

    // ---------------- 后台提取 ----------------

    /**
     * 交来主代理一轮结束后的新消息（后台提取关闭时直接返回）
     */
    void onTurnEnd(String sessionId, List<ChatMessage> newMessages, boolean memoryWritten) {
        if (closed || engine.isMemoryExtractEnabled() == false || talent.isEnabled() == false) {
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
     * 执行一次提取（同步；在后台线程里调用）
     */
    void extract(String sessionId, List<ChatMessage> messages) throws Exception {
        AgentDefinition definition = engine.resolveAgent(null, EXTRACT_AGENT);
        if (definition == null) {
            throw new IllegalStateException("Built-in agent not found: " + EXTRACT_AGENT);
        }

        String model = engine.getMemoryExtractModel();
        ReActAgent.Builder builder = engine.getAgentBuilder(definition, Assert.isEmpty(model) ? null : model);
        builder.maxTurns(engine.getMemoryExtractMaxTurns());
        ReActAgent agent = builder.build();

        Locale locale = engine.getLocale() == null ? AiI18n.getDefaultLocale() : engine.getLocale();
        String text = extraction.buildPrompt(messages, locale);

        try {
            agent.prompt(Prompt.of(text))
                    .session(InMemoryAgentSession.of(EXTRACT_AGENT + ":" + sessionId))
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

        generation.incrementAndGet();
        if (LOG.isDebugEnabled()) {
            LOG.debug("Memory extraction done (session {}, {} messages)", sessionId, messages.size());
        }
    }

    /** 某会话是否有提取在跑或有积压 */
    public boolean isExtracting(String sessionId) {
        MemoryExtractionScheduler s = scheduler;
        return s != null && s.isBusy(sessionId);
    }

    /** 会话被永久删除：丢弃其积压 */
    public void cancel(@Nullable String sessionId) {
        MemoryExtractionScheduler s = scheduler;
        if (s != null && sessionId != null) {
            s.cancel(sessionId);
        }
    }

    /** 引擎关闭 */
    public void close() {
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
