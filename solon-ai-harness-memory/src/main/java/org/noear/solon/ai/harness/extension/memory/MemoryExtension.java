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
import org.noear.solon.ai.agent.react.ReActInterceptor;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.harness.AbsHarnessExtension;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.agent.AgentDefinition;
import org.noear.solon.ai.mount.Mount;
import org.noear.solon.ai.mount.source.MountSource;
import org.noear.solon.ai.talents.cli.TerminalTalent;
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 长期记忆扩展（文件型记忆，参照 ZCode）—— 记忆能力从头到尾只接触这一个类。
 *
 * <pre>{@code
 * MemoryExtension memory = MemoryExtension.builder()
 *         .workspaceSource(FileMountSource.of(workspaceDir.resolve(".solon/memory")))  // @workspace-memory
 *         .userSource(FileMountSource.of(userHome.resolve(".solon/memory")))           // @user-memory
 *         .extractEnabled(true)              // 每轮结束后在后台补记（缺省关）
 *         .build();
 * HarnessEngine engine = HarnessEngine.of(ws, ".solon/") ... .extensionAdd(memory).build();
 * }</pre>
 *
 * <ul>
 *   <li><b>存储</b>：每个作用域一个挂载来源（本地目录或 db 等任意 {@link MountSource}），挂成隐藏挂载
 *   {@code @workspace-memory} / {@code @user-memory}（只走虚拟路径、不进 shell）；每条记忆一个 md 文件，外加由模型维护的
 *   {@code MEMORY.md} 索引。</li>
 *   <li><b>不提供工具</b>：模型用通用文件工具（read / write / edit / rm / glob / grep）读写；才能只出指令（固定规则 + 索引）。</li>
 *   <li><b>只挂主代理</b>（与 ZCode 只在主会话启用一致）：才能与拦截器经 {@code onAgentBuild} 挂到 {@code main}；
 *   主代理需要有 write / edit / rm（宿主全局禁用时记忆退化为只读，挂接时告警）。</li>
 *   <li><b>后台提取</b>（缺省关，与 ZCode 同）：主代理一轮正常结束后，在后台接着主会话的上下文再问一句——用主代理、
 *   按本轮配置，消息为本轮上下文加一条提取指令（前缀与主会话一致，能命中提示词缓存）；只依据最近约 N 条更新记忆，
 *   读写都只限记忆目录，在临时会话里跑。</li>
 *   <li><b>命令</b>：{@code /memory} 整理记忆（合并重复、删除过时、修复索引），按实际启用的目录生成。</li>
 * </ul>
 *
 * <p><b>开关语义</b>：{@link #setEnabled} 同时控制才能、拦截器、后台提取与 {@code /memory} 命令；挂载保留不动。</p>
 *
 * <p><b>钩子</b>：{@code onAttach} 添加挂载并注册命令；{@code onAgentBuild} 给主代理挂才能与拦截器；
 * {@code onSessionRemove} 丢弃该会话待处理的提取并中止正在进行的那次；{@code onDetach} 停止后台提取并撤掉挂载。</p>
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
public class MemoryExtension extends AbsHarnessExtension {
    private static final Logger LOG = LoggerFactory.getLogger(MemoryExtension.class);

    /** 后台提取的运行名（临时会话标识前缀；提取用主代理，不是另一个代理定义） */
    public static final String EXTRACT_AGENT = "memory-extract";
    /** 每个记忆目录的索引文件名（由模型维护，每次运行加载进指令） */
    public static final String INDEX_FILE = MemoryStore.INDEX_FILE;

    private final MemoryTalent talent;
    private final MemoryInterceptor interceptor;
    private final MemoryCommand command;
    private final boolean commandEnabled;
    /** 记忆被后台改动的代数（提取完成或宿主通知时递增；拦截器据此决定是否重读索引） */
    private final AtomicLong generation = new AtomicLong();

    private volatile boolean extractEnabled;
    private volatile String extractModel;
    private volatile int extractMaxTurns;

    private volatile HarnessEngine engine;
    private volatile MemoryExtractor extractor;

    private MemoryExtension(Builder b) {
        MemoryStore store = new MemoryStore(b.workspaceSource, b.userSource);
        for (Map.Entry<MemoryScope, int[]> e : b.indexLimits.entrySet()) {
            store.indexLimit(e.getKey(), e.getValue()[0], e.getValue()[1]);
        }
        this.talent = new MemoryTalent(store);
        this.interceptor = new MemoryInterceptor(this);
        this.command = new MemoryCommand(this);
        this.commandEnabled = b.command;
        this.extractEnabled = b.extractEnabled;
        this.extractModel = b.extractModel;
        this.extractMaxTurns = b.extractMaxTurns;
    }

    public static Builder builder() {
        return new Builder();
    }

    // ==================== 钩子 ====================

    /**
     * 挂到引擎上：添加记忆挂载（别名已被宿主占用时抛出，不悄悄顶掉宿主的挂载）、注册 {@code /memory}。
     */
    @Override
    public void onAttach(HarnessEngine engine) {
        List<Mount> mounts = talent.getMounts();
        for (Mount mount : mounts) {
            if (engine.hasMount(mount.getAlias())) {
                throw new IllegalStateException("Mount alias is already in use: " + mount.getAlias());
            }
        }

        HarnessEngine previous = bindEngine(engine);
        for (Mount mount : mounts) {
            engine.addMount(mount);
        }

        this.engine = engine;
        this.extractor = new MemoryExtractor(this, engine);

        // 同一引擎上再次挂接时命令已在命令表里（命令表不能注销）
        if (commandEnabled && previous != engine) {
            command.setEnabled(isEnabled());
            engine.getCommandRegistry().register(command);
        }

        for (String tool : new String[]{TerminalTalent.TOOL_WRITE, TerminalTalent.TOOL_EDIT, TerminalTalent.TOOL_RM}) {
            if (engine.getDisallowedTools().contains(tool)) {
                LOG.warn("[Memory] Tool '{}' is disallowed on this engine; the main agent cannot maintain long-term memory with it", tool);
            }
        }
    }

    /** 只给主代理挂（子代理不带记忆的规则与索引） */
    @Override
    public void onAgentBuild(HarnessEngine engine, String agentName, ReActAgent.Builder agentBuilder) {
        if (AgentDefinition.AGENT_MAIN.equals(agentName)) {
            agentBuilder.defaultTalentAdd(talent);
            agentBuilder.defaultInterceptorAdd(interceptor);
        }
    }

    /** 会话被永久删除：丢弃待处理的提取、中止正在进行的那次（清理类，不判开关；幂等） */
    @Override
    public void onSessionRemove(HarnessEngine engine, String sessionId) {
        MemoryExtractor x = extractor;
        if (x != null && isBoundTo(engine)) {
            x.cancel(sessionId);
        }
    }

    /** 有提取正在执行时不静默（引擎池回收会把它中途停掉）；失败后留待下一轮的积压不算 */
    @Override
    public boolean isQuiescent(HarnessEngine engine) {
        MemoryExtractor x = extractor;
        return x == null || x.isRunning() == false;
    }

    /** 停止后台提取并撤掉挂载（引擎关闭时只停提取） */
    @Override
    public void onDetach(HarnessEngine engine) {
        if (isBoundTo(engine) == false) {
            return;
        }
        MemoryExtractor x = extractor;
        if (x != null) {
            x.close();
        }
        if (engine.isClosed() == false) {
            for (MemoryScope scope : talent.getStore().getScopes()) {
                engine.removeMount(scope.getAlias());
            }
        }
    }

    @Override
    public void setEnabled(Boolean enabled) {
        super.setEnabled(enabled);
        talent.setEnabled(isEnabled());
        command.setEnabled(isEnabled());
    }

    // ==================== 访问 ====================

    /** 已启用的作用域（按 USER、WORKSPACE 顺序） */
    public List<MemoryScope> getScopes() {
        return getStore().getScopes();
    }

    /**
     * 作用域的记忆来源（纯虚拟视图：与模型经 {@code @workspace-memory} / {@code @user-memory} 读写的是同一份）；未启用时为 null。
     *
     * <p>宿主的管理面板据此增删改；改完调用 {@link #notifyChanged()}，运行中的会话会在下一步收到索引更新。</p>
     */
    public @Nullable MountSource getSource(MemoryScope scope) {
        return getStore().getSource(scope);
    }

    /** 读取作用域的 {@link #INDEX_FILE} 索引（按上限截断，并与实际文件对账） */
    public MemoryIndex loadIndex(MemoryScope scope) {
        return getStore().loadIndex(scope);
    }

    /** 扫描作用域的记忆文件清单（每个文件只读 frontmatter；按修改时间倒序，有上限） */
    public List<MemoryManifestEntry> scanManifest(MemoryScope scope) {
        return getStore().scanManifest(scope);
    }

    /**
     * 按对账结果增量修复索引（补上漏写的文件、去掉指向已删文件的行，其余原样保留）；改动后通知运行中的会话。
     *
     * <p>供宿主的管理面板「同步索引」使用；索引本身仍由模型维护，这里不整份重生成。</p>
     *
     * @return 是否改动了索引
     */
    public boolean syncIndex(MemoryScope scope) throws IOException {
        boolean changed = getStore().syncIndex(scope);
        if (changed) {
            notifyChanged();
        }
        return changed;
    }

    /**
     * 宿主在外部改了记忆（如管理面板增删改）后调用：运行中的会话会在下一步收到索引更新
     */
    public void notifyChanged() {
        generation.incrementAndGet();
    }

    /** 是否在每轮结束后后台提取 */
    public boolean isExtractEnabled() {
        return extractEnabled;
    }

    public void setExtractEnabled(boolean extractEnabled) {
        this.extractEnabled = extractEnabled;
    }

    /** 后台提取用的模型（null 时与本轮主会话同一模型，前缀缓存才能命中） */
    public @Nullable String getExtractModel() {
        return extractModel;
    }

    public void setExtractModel(@Nullable String extractModel) {
        this.extractModel = extractModel;
    }

    /** 后台提取的最大回合数 */
    public int getExtractMaxTurns() {
        return extractMaxTurns;
    }

    /** 某会话是否有提取在跑或有积压 */
    public boolean isExtracting(String sessionId) {
        MemoryExtractor x = extractor;
        return x != null && x.isBusy(sessionId);
    }

    // ==================== 包内 ====================

    MemoryTalent getTalent() {
        return talent;
    }

    MemoryStore getStore() {
        return talent.getStore();
    }

    ReActInterceptor getInterceptor() {
        return interceptor;
    }

    long getGeneration() {
        return generation.get();
    }

    /** 主代理一轮正常结束：交来本轮上下文与新消息（后台提取关闭或未挂接时直接返回） */
    void onTurnEnd(ReActTrace trace, List<ChatMessage> fresh, boolean memoryWritten) {
        MemoryExtractor x = extractor;
        if (x == null || extractEnabled == false || talent.isEnabled() == false) {
            return;
        }
        x.onTurnEnd(trace, fresh, memoryWritten);
    }

    @Nullable
    HarnessEngine getEngine() {
        return engine;
    }

    // ==================== Builder ====================

    public static class Builder {
        private MountSource workspaceSource;
        private MountSource userSource;
        private final Map<MemoryScope, int[]> indexLimits = new EnumMap<>(MemoryScope.class);
        private boolean extractEnabled = false;
        private String extractModel;
        private int extractMaxTurns = 5;
        private boolean command = true;

        /** 本工作区（项目）记忆来源，挂为 {@code @workspace-memory}（本地目录用 {@code FileMountSource}，也可以是 db 等实现） */
        public Builder workspaceSource(@Nullable MountSource source) {
            this.workspaceSource = source;
            return this;
        }

        /** 跨项目的用户记忆来源，挂为 {@code @user-memory} */
        public Builder userSource(@Nullable MountSource source) {
            this.userSource = source;
            return this;
        }

        /** 某个作用域索引的加载上限（缺省：工作区 200 行 / 25000 字符，用户 100 行 / 12000 字符） */
        public Builder indexLimit(MemoryScope scope, int maxLines, int maxChars) {
            this.indexLimits.put(scope, new int[]{maxLines, maxChars});
            return this;
        }

        /** 每轮结束后后台提取（缺省 false） */
        public Builder extractEnabled(boolean extractEnabled) {
            this.extractEnabled = extractEnabled;
            return this;
        }

        /** 后台提取用的模型（缺省与本轮主会话同一模型；换模型就命中不了主会话的提示词缓存） */
        public Builder extractModel(@Nullable String extractModel) {
            this.extractModel = extractModel;
            return this;
        }

        /** 后台提取的最大回合数（缺省 5，至少 1） */
        public Builder extractMaxTurns(int extractMaxTurns) {
            this.extractMaxTurns = Math.max(1, extractMaxTurns);
            return this;
        }

        /** 是否注册 {@code /memory} 命令（缺省 true） */
        public Builder command(boolean command) {
            this.command = command;
            return this;
        }

        /**
         * @throws IllegalStateException 两个来源都没配置
         */
        public MemoryExtension build() {
            if (workspaceSource == null && userSource == null) {
                throw new IllegalStateException("MemoryExtension requires workspaceSource or userSource");
            }
            return new MemoryExtension(this);
        }
    }
}
