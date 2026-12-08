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

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import org.noear.solon.ai.harness.i18n.HarnessI18n;
import org.noear.solon.ai.harness.session.SessionOwnership;
import org.noear.solon.ai.harness.session.OwnerCheck;
import org.noear.solon.ai.harness.session.NotOwnerException;
import org.noear.solon.ai.harness.scope.InputScope;
import org.noear.solon.Utils;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.AgentSessionProvider;
import org.noear.solon.ai.agent.history.HistoryPolicies;
import org.noear.solon.ai.agent.history.HistoryPolicy;
import org.noear.solon.ai.agent.react.ReActAgent;
import org.noear.solon.ai.agent.react.ReActRequest;
import org.noear.solon.ai.agent.react.intercept.HITLInterceptor;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.react.intercept.CompressionStrategy;
import org.noear.solon.ai.agent.react.intercept.StopLoopInterceptor;
import org.noear.solon.ai.agent.react.intercept.compress.HierarchicalCompressionStrategy;
import org.noear.solon.ai.chat.CacheControl;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.harness.agent.*;
import org.noear.solon.ai.harness.agent.TaskCompletionDelivery;
import org.noear.solon.ai.harness.agent.TaskTalent;
import org.noear.solon.ai.harness.command.Command;
import org.noear.solon.ai.harness.command.CommandRegistry;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.InputOutcome;
import org.noear.solon.ai.harness.input.RejectReason;
import org.noear.solon.ai.harness.hitl.BashToolStrategy;
import org.noear.solon.ai.harness.hitl.RememberedApprovals;
import org.noear.solon.ai.harness.hitl.WriteToolStrategy;
import org.noear.solon.ai.harness.permission.PermissionContext;
import org.noear.solon.ai.harness.spi.InputBacklog;
import org.noear.solon.ai.harness.session.HarnessAttrs;
import org.noear.solon.ai.harness.session.SessionSelections;
import org.noear.solon.ai.harness.session.SessionStatus;
import org.noear.solon.ai.harness.agent.AgentDefinition;

import org.noear.solon.ai.harness.permission.PermissionRule;
import org.noear.solon.ai.mcp.client.McpClientProvider;
import org.noear.solon.ai.mount.*;
import org.noear.solon.ai.mount.catalog.*;
import org.noear.solon.ai.mount.source.MountSource;
import java.util.concurrent.atomic.AtomicInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.noear.solon.ai.mount.source.ClasspathMountSource;
import org.noear.solon.ai.harness.agent.ToolName;
import org.noear.solon.ai.talents.cli.*;
import org.noear.solon.ai.ignore.IgnoreRules;
import org.noear.solon.ai.talents.code.CodeTalent;
import org.noear.solon.ai.talents.todo.TodoTalent;
import org.noear.solon.ai.talents.lsp.LspManager;
import org.noear.solon.ai.talents.lsp.LspServerParameters;
import org.noear.solon.ai.talents.lsp.LspTalent;
import org.noear.solon.ai.mcp.client.McpServerParameters;
import org.noear.solon.ai.talents.memory.MemoryScope;
import org.noear.solon.ai.talents.memory.MemoryStore;
import org.noear.solon.ai.talents.memory.MemoryTalent;

import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.noear.solon.ai.talents.gateway.openapi.ApiSource;
import org.noear.solon.ai.talents.gateway.openapi.ApiSourceClient;
import org.noear.solon.ai.talents.gateway.OpenApiGatewayTalent;
import org.noear.solon.ai.talents.gateway.McpGatewayTalent;
import org.noear.solon.ai.talents.web.CodeSearchTalent;
import org.noear.solon.ai.talents.web.WebfetchTalent;
import org.noear.solon.ai.talents.web.WebsearchTalent;
import org.noear.solon.core.util.Assert;
import org.noear.solon.lang.Nullable;
import org.noear.solon.ai.harness.inbox.ProgramDispatcher;
import org.noear.solon.ai.harness.inbox.ProgramRound;
import org.noear.solon.ai.harness.inbox.RoundResult;
import org.noear.solon.lang.Internal;
import org.noear.solon.lang.Preview;
import org.noear.solon.net.http.HttpUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Harness 引擎
 *
 * @author noear
 * @since 4.0
 */
@Preview("3.10")
public class HarnessEngine {
    private static final Logger LOG = LoggerFactory.getLogger(HarnessEngine.class);

    public final static String ATTR_CWD = HarnessAttrs.LEGACY_CWD;
    private static final String BUILTIN_AGENT_MOUNT = BuiltinAgentI18n.MOUNT_ALIAS;
    private static final String BUILTIN_AGENT_PATH = "META-INF/solon/ai/harness/agents/";

    /**
     * 会话属性：本轮实际生效的子代理名（含 {@code @子代理} 解析结果）。
     *
     * <p>由 {@code handle} 在返回 {@link InputOutcome.Kind#TASK TASK} 时自动写入，
     * 主代理归一为 {@code "main"}。HITL 续流（审批请求通常不带 selectedAgent）
     * 与事件侧「源代理判定」均以它为准：trace 按代理名分 key，取错代理会取不到挂起的
     * tool_calls，表现为续跑空转。无状态宿主（如 Web 的跨请求审批）不必再自建记忆。</p>
     *
     * @since 4.2.0
     */
    public final static String ATTR_AGENT_EFFECTIVE = HarnessAttrs.AGENT_EFFECTIVE;

    private final ReentrantLock agentLock = new ReentrantLock();

    protected final HarnessOptions options;

    /** 引擎自建的默认技能目录（订阅挂载变更、持有技能禁用列表）。 */
    private final DefaultSkillCatalog skillCatalog;
    private final DefaultAgentCatalog agentCatalog;

    private final CodeTalent codeTalent;
    private final ProjectRulesTalent projectRulesTalent;
    private final TodoTalent todoTalent;
    private final TaskTalent taskTalent;

    private final ClockTalent clockTalent;

    private final WebfetchTalent webfetchTalent;
    private final WebsearchTalent websearchTalent;
    private final CodeSearchTalent codeSearchTalent;

    private final LspManager lspManager;
    private final LspTalent lspTalent;

    private final McpGatewayTalent mcpGatewayTalent;
    private final OpenApiGatewayTalent openApiGatewayTalent;

    private final HarnessMemory memory;

    private final TerminalTalent terminalTalent;
    private final SkillTalent skillTalent;

    /** 输入受理流水线（handle 的实现）。 */
    private final InputPipeline inputPipeline;
    /** 会话控制面（admit/status/isIdle/中断第一段的实现）。 */
    private final SessionControl sessionControl;
    private final ProgramInbox programInbox;

    private final AgentManager agentManager;

    private volatile ReActAgent mainAgent; //允许运行时切换

    public String getName() {
        return getMainAgent().name();
    }

    public CommandRegistry getCommandRegistry() {
        return options.commandRegistry;
    }

    public AgentManager getAgentManager() {
        return agentManager;
    }

    public ContextCompressionInterceptor getCompressionInterceptor() {
        return options.getCompressionInterceptor();
    }

    public StopLoopInterceptor getStopLoopInterceptor() {
        return options.getStopLoopInterceptor();
    }

    /**
     * 是否要求每轮都有作用域（见 {@link Builder#scopeRequired}）
     *
     * @since 4.2.0
     */
    public boolean isScopeRequired() {
        return options.isScopeRequired();
    }

    /**
     * 请求级作用域解析器（可为 null）
     *
     * @since 4.2.0
     */
    @Nullable
    public InputScopeResolver getScopeResolver() {
        return options.getScopeResolver();
    }

    /**
     * 会话归属（多节点单写者租约；单机为 {@link SessionOwnership#LOCAL}）
     *
     * @since 4.2.0
     */
    public SessionOwnership getSessionOwnership() {
        return options.getSessionOwnership();
    }

    /**
     * 会话归属检查（多节点单写者）：本节点持有、或首次认领成功时 {@code isOwned()} 为 true。
     *
     * <p>{@code handle} 第 0 步已内置本检查；其它<b>写</b>门面（queue / steer / goal / loop / interrupt）也先调它，
     * 非持有节点不得在本地内存里改会话状态并写快照（否则两个节点同时写同一个会话）。
     * 在没有任何节点持有的会话上调用，本节点成为持有者。单机（{@link SessionOwnership#LOCAL}）恒为持有。</p>
     *
     * <p>可以在取会话之前调用（只看 sessionId）：非持有节点不应把会话从共享存储加载进自己的内存。</p>
     *
     * @since 4.2.0
     */
    public OwnerCheck checkOwner(@Nullable String sessionId) {
        return sessionControl.checkOwner(sessionId);
    }

    /** @see #checkOwner(String) */
    public OwnerCheck checkOwner(@Nullable AgentSession session) {
        return sessionControl.checkOwner(session == null ? null : session.getSessionId());
    }

    /**
     * 要求本节点持有会话，否则抛 {@link NotOwnerException}（宿主按 {@code getOwner()} 转发）
     *
     * @since 4.2.0
     */
    public void requireOwner(@Nullable String sessionId) {
        OwnerCheck check = checkOwner(sessionId);
        if (check.isOwned() == false) {
            throw new NotOwnerException(sessionId, check.getOwner());
        }
    }

    /**
     * 取已存在的会话，不存在时抛 {@link IllegalArgumentException}（不新建）。
     *
     * <p>管理接口拿到的是外部传入的会话 ID：用 {@link #getSession(String)} 会把不存在（或已删除）的会话建出来。</p>
     *
     * @since 4.2.0
     */
    public AgentSession requireSession(String sessionId) {
        AgentSession session = getSessionOrNull(sessionId);
        if (session == null) {
            throw new IllegalArgumentException("Session not found: " + sessionId);
        }
        return session;
    }

    /**
     * 引擎是否已关闭（{@link #shutdown()} 之后）。关闭后 {@code handle} 返回
     * {@code REJECTED} + {@code RejectReason.ENGINE_CLOSED}。
     *
     * @since 4.2.0
     */
    public boolean isClosed() {
        return closed.get();
    }

    public CacheControl getCacheControl() {
        return options.getCacheControl();
    }

    // ========== 权限系统 ==========

    /**
     * 获取当前权限上下文
     */
    public PermissionContext getPermissionContext() {
        return options.getPermissionContext();
    }

    /**
     * 添加权限规则
     */
    public void addPermissionRule(PermissionRule rule) {
        assertMutable("addPermissionRule");
        if (rule != null) {
            options.updatePermissionContext(ctx -> ctx.addRule(rule));
        }
    }

    /**
     * 批量添加权限规则
     */
    public void addPermissionRules(List<PermissionRule> rules) {
        assertMutable("addPermissionRules");
        if (Utils.isNotEmpty(rules)) {
            options.updatePermissionContext(ctx -> ctx.addRules(rules));
        }
    }


    public HITLInterceptor getHitlInterceptor() {
        return options.getHitlInterceptor();
    }

    public TerminalTalent getTerminalTalent() {
        return terminalTalent;
    }

    public SkillTalent getSkillTalent() {
        return skillTalent;
    }

    /**
     * harness 状态数据来源（会话级状态，如 TODO 清单；不对模型的文件工具开放）。
     *
     * @since 4.2.0
     */
    public MountSource getStateSource() {
        return options.getStateSource();
    }

    /**
     * 工作区来源（harness 写入工作区的产物经它落地，如子任务超长结果、生成的子代理定义）。
     *
     * <p>当前引擎总是按 workspace 创建本地来源；模型文件工具与 bash 也都直接操作 workspace 本地文件。
     * 远程工作区需要先有同步机制，见 {@code MountManager(String, MountSource)} 的说明。</p>
     *
     * @since 4.2.0
     */
    public MountSource getWorkspaceSource() {
        return options.mountManager.getWorkspaceSource();
    }

    public TodoTalent getTodoTalent() {
        return todoTalent;
    }

    public TaskTalent getTaskTalent() {
        return taskTalent;
    }

    /** 经本引擎装配、正在执行的请求数（stream 从订阅到本轮 afterRun 回调执行完 / call 执行期间） */
    private final AtomicInteger activeRuns = new AtomicInteger();
    /** 已受理、尚未开流的请求所持的受理占位（释放、超时或被中断清除后失效，判定时顺带清掉） */
    private final Set<AdmissionGate.Hold> admissions = ConcurrentHashMap.newKeySet();

    /**
     * 是否静默（可安全回收）：没有已受理、尚未结束的请求，没有还在跑的子任务，且所有扩展都没有需要本引擎继续存活的后台工作
     * （见 {@link HarnessExtension#isQuiescent}，如活跃的 goal、定时任务）。供宿主按空闲回收引擎（如 host 模块的引擎池）。
     *
     * <p>子任务单独算：父流被取消后子任务线程可能还在跑（如卡在长工具调用里），此时请求已结束。
     * 若引擎在这时被回收、同租户新建一个引擎，新引擎看不到这些子任务，
     * {@code status(session).isRemovable()} 会放行删除，子任务结束时就把刚删掉的子会话写回来。</p>
     *
     * <p>「尚未结束」从受理算起（{@code handle} 返回 TASK、宿主还没订阅时已算），到本轮经
     * {@code InputOutcome#afterRun} 登记的回调执行完为止：回调里续发积压时，引擎不会在两轮之间的空档里被回收。
     * 宿主拿到 TASK 既不订阅也不 {@code discard} 时，最多挡一个占位时限（{@code admissionTimeoutMs}）。</p>
     *
     * @since 4.2.0
     */
    public boolean isQuiescent() {
        if (activeRuns.get() > 0 || hasLiveAdmission() || programInbox.hasWork() || taskTalent.hasRunningSubtasks()) {
            return false;
        }

        for (HarnessExtension extension : options.getExtensions()) {
            try {
                if (extension.isQuiescent(this) == false) {
                    return false;
                }
            } catch (Throwable e) {
                // 判定异常按「不静默」处理：宁可晚回收，不可误回收
                LOG.warn("HarnessExtension isQuiescent failed: {}", extension.getClass().getName(), e);
                return false;
            }
        }
        return true;
    }

    /** 是否有已受理、尚未开流的请求（顺带清掉已失效的占位登记） */
    private boolean hasLiveAdmission() {
        boolean live = false;
        for (Iterator<AdmissionGate.Hold> it = admissions.iterator(); it.hasNext(); ) {
            if (it.next().getAsBoolean()) {
                live = true;
            } else {
                it.remove();
            }
        }
        return live;
    }

    /**
     * 正在执行的请求数（流式请求从订阅算起，到本轮 afterRun 回调执行完为止）
     *
     * @since 4.2.0
     */
    public int getActiveRunCount() {
        return activeRuns.get();
    }

    /**
     * 释放引擎持有的资源
     *
     * <p>三件事：① 通知全部扩展 {@link HarnessExtension#onDetach}（让扩展回收自己在
     * onAttach 里建到<b>引擎之外</b>的资源，如 JVM 单例调度器上的 job、独立线程池、长连接——
     * 引擎本身不知道这些资源的存在）；② 关闭子代理委派的私有执行器；③ 释放本引擎认领过的会话租约
     * （多节点时让其它节点可以接管）。</p>
     *
     * <p>顺序：先扩展后执行器——扩展的清理动作（如停调度）不应与执行器回收并发。</p>
     *
     * <p>执行器线程为守护线程，不调用也不会阻塞 JVM 退出；
     * 需要回收线程时（如测试、长驻进程中的引擎热替换）显式调用。</p>
     *
     * <p>本方法幂等：只有第一次调用会回调 onDetach 与回收资源，之后的调用直接返回。</p>
     */
    public void shutdown() {
        shutdown(options.getExtensions());
    }

    /**
     * 关闭并回收资源：只对给定的扩展回调 onDetach（正常关闭时是全部扩展，构建半途失败时只有已挂接成功的那些）。
     */
    private void shutdown(List<HarnessExtension> attached) {
        if (closed.compareAndSet(false, true) == false) {
            return; // 幂等
        }

        quietly("program inbox", programInbox::close);

        // 不判 isEnabled()：清理不得被开关阻止（与 removeExtension 同口径）
        for (HarnessExtension extension : attached) {
            try {
                extension.onDetach(this);
            } catch (Throwable e) {
                // 清理期异常不得打断其余扩展与执行器回收
                LOG.warn("HarnessExtension onDetach failed on shutdown: {}", extension.getClass().getName(), e);
            }
        }

        quietly("taskExecutor", taskTalent::shutdown);
        if (memory != null) {
            quietly("memory", memory::close);
        }
        // LSP 子进程与 MCP 连接归引擎所有：引擎池回收时不关会泄漏进程与连接
        quietly("lsp", lspManager::shutdownAll);
        quietly("mcp", () -> {
            for (String name : new ArrayList<>(mcpGatewayTalent.getMcpServerNames())) {
                quietly("mcp:" + name, () -> mcpGatewayTalent.removeMcpServer(name));
            }
        });
        sessionControl.releaseAllOwnership();
    }

    private static void quietly(String what, Runnable action) {
        try {
            action.run();
        } catch (Throwable e) {
            LOG.warn("[Harness] shutdown step failed: {}", what, e);
        }
    }

    private final AtomicBoolean closed = new AtomicBoolean();

    public CodeTalent getCodeTalent() {
        return codeTalent;
    }

    /**
     * 项目规范才能（AGENTS.md）：主代理与所有子代理都挂
     *
     * @since 4.2.0
     */
    public ProjectRulesTalent getProjectRulesTalent() {
        return projectRulesTalent;
    }

    /**
     * 记忆才能（未配置任何记忆来源时为 null）
     */
    public @Nullable MemoryTalent getMemoryTalent() {
        return memory == null ? null : memory.getTalent();
    }

    /**
     * 记忆运行时：才能、拦截器与后台提取（未配置任何记忆来源时为 null）
     *
     * @since 4.3.0
     */
    public @Nullable HarnessMemory getMemory() {
        return memory;
    }

    public CodeSearchTalent getCodeSearchTalent() {
        return codeSearchTalent;
    }

    public ClockTalent getClockTalent() {
        return clockTalent;
    }

    public WebsearchTalent getWebsearchTalent() {
        return websearchTalent;
    }

    public WebfetchTalent getWebfetchTalent() {
        return webfetchTalent;
    }

    public McpGatewayTalent getMcpGatewayTalent() {
        return mcpGatewayTalent;
    }

    public OpenApiGatewayTalent getOpenApiGatewayTalent() {
        return openApiGatewayTalent;
    }

    public LspTalent getLspTalent() {
        return lspTalent;
    }

    public AgentSessionProvider getSessionProvider() {
        return options.getSessionProvider();
    }

    public SkillCatalog getSkillCatalog() {
        return skillTalent.getSkillCatalog();
    }

    public AgentCatalog getAgentCatalog() {
        return agentCatalog;
    }

    // ========== 配置读取（代理到 options） ==========

    public String getHarnessHome() {
        return options.getHarnessHome();
    }

    /**
     * 进程工作目录（{@code user.dir}）。与工作区、会话当前目录都无关，多工作区宿主里用错就会读错目录。
     *
     * 要工作区用 {@link #getWorkspace()}，要会话当前目录用 {@code getSessionCwd(session)}
     */
    public String getUserDir() {
        return System.getProperty("user.dir");
    }

    public String getHarnessSessionsDir() {
        return options.getHarnessSessionsDir();
    }

    public String getHarnessSkillsDir() {
        return options.getHarnessSkillsDir();
    }

    public String getHarnessAgentsDir() {
        return options.getHarnessAgentsDir();
    }

    public String getHarnessCommandsDir() {
        return options.getHarnessCommandsDir();
    }

    public String getHarnessMemoryDir() {
        return options.getHarnessMemoryDir();
    }

    public String getHarnessChannelsDir() {
        return options.getHarnessChannelsDir();
    }

    /**
     * @deprecated 4.3.0 返回的是目录名（如 {@code .hh/sessions/}），用 {@link #getHarnessSessionsDir()}；
     * 要技能 / 代理清单用 {@link #getSkills()} / {@link #getAgents()}
     */
    @Deprecated
    public String getHarnessSessions() {
        return getHarnessSessionsDir();
    }

    /**
     * @deprecated 4.3.0 返回的是目录名（如 {@code .hh/skills/}），用 {@link #getHarnessSkillsDir()}；
     * 要技能清单用 {@link #getSkills()}
     */
    @Deprecated
    public String getHarnessSkills() {
        return getHarnessSkillsDir();
    }

    /**
     * @deprecated 4.3.0 返回的是目录名（如 {@code .hh/agents/}），用 {@link #getHarnessAgentsDir()}；
     * 要代理清单用 {@link #getAgents()}
     */
    @Deprecated
    public String getHarnessAgents() {
        return getHarnessAgentsDir();
    }

    /**
     * @deprecated 4.3.0 返回的是目录名（如 {@code .hh/commands/}），用 {@link #getHarnessCommandsDir()}
     */
    @Deprecated
    public String getHarnessCommands() {
        return getHarnessCommandsDir();
    }

    /**
     * @deprecated 4.3.0 返回的是目录名（如 {@code .hh/memory/}），用 {@link #getHarnessMemoryDir()}
     */
    @Deprecated
    public String getHarnessMemory() {
        return getHarnessMemoryDir();
    }

    /**
     * @deprecated 4.3.0 返回的是目录名（如 {@code .hh/channels/}），用 {@link #getHarnessChannelsDir()}
     */
    @Deprecated
    public String getHarnessChannels() {
        return getHarnessChannelsDir();
    }


    /**
     * 用户主目录
     */
    public String getUserHome() {
        return System.getProperty("user.home");
    }

    public String getUserAgent() {
        return options.getUserAgent();
    }

    /**
     * 命令前缀（默认 "/"）
     *
     * @since 4.2.0
     */
    public String getCommandPrefix() {
        return options.getCommandPrefix();
    }

    /**
     * 子代理提及前缀（默认 "@"）
     *
     * @since 4.2.0
     */
    public String getAgentPrefix() {
        return options.getAgentPrefix();
    }

    /**
     * 引擎实例的默认语言（未配置时为 null，即用全局默认语言）。
     *
     * <p>只在输入没有指定语言时生效，见 {@link #localeOf(HarnessInput)}。没有输入的场景（如 goal 生成提示词、
     * 门面 API 的说明文字）直接用它。</p>
     *
     * @since 4.2.0
     */
    public @Nullable Locale getLocale() {
        return options.getLocale();
    }

    /**
     * 一次输入的生效语言：输入指定的优先，没有时用引擎实例的默认语言（都没有为 null，即用全局默认语言）。
     *
     * <p>引擎在受理时取一次并下传到整条链路：本轮请求的 {@code options.locale}（协议指令、才能指令与工具描述、
     * 工具参数 {@code __locale}、HITL 理由、子代理）、命令上下文、忙碌 / 待审批提示、附件前缀。
     * 程序轮次（goal / loop）的输入不带语言，因此用引擎实例的默认语言。</p>
     *
     * <p>不会回写到输入：进积压时只保存输入自己指定的语言，续发时再按本规则取值。</p>
     *
     * <p>续流（HITL 审批后继续、resume、/continue）不是新的一轮：输入没指定语言时，本轮请求不设语言，
     * 由智能体沿用被中断那一轮的语言（见 {@code ReActTrace#getRunLocale()}），所以 {@code decide} 不需要语言参数。
     * 本方法本身仍只看输入与引擎（续流被“会话忙”拒绝时的提示按它出）。</p>
     *
     * @param input 输入（可为 null）
     * @since 4.2.0
     */
    public @Nullable Locale localeOf(@Nullable HarnessInput input) {
        if (input != null && input.getLocale() != null) {
            return input.getLocale();
        }
        return options.getLocale();
    }

    /**
     * 一次会话的生效语言：会话当前轨迹的语言优先（它有本轮的语言），没有轨迹时用引擎实例的默认语言。
     *
     * <p>宿主手上只有会话时用它（如发取消回执、中断文案），不必自己取轨述再取语言。</p>
     *
     * @param session 会话（可为 null）
     * @since 4.2.0
     */
    public @Nullable Locale localeOf(@Nullable AgentSession session) {
        Locale sessionLocale = HarnessI18n.localeOf(session);
        if (sessionLocale != null) {
            return sessionLocale;
        }
        return options.getLocale();
    }

    public String getWorkspace() {
        return options.getWorkspace();
    }

    /**
     * 会话工作目录（宿主与工具共用的唯一口径）。
     *
     * <p>未显式设置时回退到 {@link #getWorkspace()}。先前宿主各自写
     * {@code attrs().getOrDefault(ATTR_CWD, ".")}：既把引擎内部键当私有状态用，
     * 又硬编码了与工作区默认值不一致的 {@code "."}。宿主一律改用本方法。</p>
     *
     * @since 4.2.0
     */
    public String getSessionCwd(AgentSession session) {
        if (session == null) return getWorkspace();
        Object value = session.attrs().get(ATTR_CWD);
        if (value == null) {
            // 重启后内存键为空：从随快照持久的副本回填（只回填仍符合策略的）
            Object persisted = session.getContext().get(HarnessAttrs.SESSION_CWD);
            if (persisted instanceof String && ((String) persisted).isEmpty() == false && isCwdAllowed((String) persisted)) {
                session.attrs().putIfAbsent(ATTR_CWD, persisted);
                value = session.attrs().get(ATTR_CWD);
            }
        }
        return value == null ? getWorkspace() : String.valueOf(value);
    }

    /**
     * 设置会话工作目录（null/空 表示清除，回退到工作区默认值）。
     *
     * @since 4.2.0
     */
    public void setSessionCwd(AgentSession session, String cwd) {
        if (session == null) return;
        if (cwd == null || cwd.trim().isEmpty()) {
            session.attrs().remove(ATTR_CWD);
            session.getContext().remove(HarnessAttrs.SESSION_CWD);
        } else {
            checkCwdPolicy(cwd);
            session.attrs().put(ATTR_CWD, cwd);
            session.getContext().put(HarnessAttrs.SESSION_CWD, cwd);
        }
    }

    /** 会话工作目录仅在未设置时补写（首次进入时定位，不覆盖用户后续选择）。@since 4.2.0 */
    public void setSessionCwdIfAbsent(AgentSession session, String cwd) {
        if (session == null || cwd == null || cwd.trim().isEmpty()) return;
        checkCwdPolicy(cwd);
        if (session.attrs().putIfAbsent(ATTR_CWD, cwd) == null) {
            session.getContext().put(HarnessAttrs.SESSION_CWD, cwd);
        }
    }

    // ========== 会话主体（租户 / 用户） ==========

    /**
     * 会话主体（未设置为 null）。随快照持久化，是作用域解析器识别「这个会话属于谁」的唯一口径
     * （见 {@code InputScopeResolver#byPrincipal}），不必再把租户编码进 sessionId。
     *
     * @since 4.2.0
     */
    @Nullable
    public String getSessionPrincipal(@Nullable AgentSession session) {
        return SessionSelections.principalOf(session);
    }

    /**
     * 设置会话主体（创建会话时由宿主根据登录身份写入）。<b>设置后不可改</b>：再次设置相同值是空操作，
     * 设置不同值抛 {@link SecurityException}（防止把 A 的会话交给 B 继续用）。确需迁移用 {@link #rebindSessionPrincipal}。
     *
     * @since 4.2.0
     */
    public void setSessionPrincipal(AgentSession session, String principal) {
        Objects.requireNonNull(session, "session");
        if (Assert.isEmpty(principal)) {
            throw new IllegalArgumentException("principal is empty");
        }
        synchronized (session.attrs()) {
            String current = SessionSelections.principalOf(session);
            if (current == null) {
                SessionSelections.setPrincipal(session, principal);
            } else if (current.equals(principal) == false) {
                throw new SecurityException("Session principal is immutable: " + session.getSessionId());
            }
        }
    }

    /**
     * 管理操作：把会话改绑到另一个主体（如账号合并）。不受 {@code runtimeMutable} 约束，调用方自行鉴权。
     *
     * @since 4.2.0
     */
    public void rebindSessionPrincipal(AgentSession session, @Nullable String principal) {
        Objects.requireNonNull(session, "session");
        synchronized (session.attrs()) {
            SessionSelections.setPrincipal(session, principal);
        }
    }

    /** 会话目录是否符合 cwdPolicy（未配置时恒为 true） */
    private boolean isCwdAllowed(String cwd) {
        try {
            checkCwdPolicy(cwd);
            return true;
        } catch (SecurityException e) {
            LOG.warn("[Harness] persisted session cwd is out of policy, ignored: {}", cwd);
            return false;
        }
    }

    /**
     * 运行期全局配置锁：{@code runtimeMutable=false}（SERVER 缺省）时拒绝修改引擎级全局配置。
     * 这些修改会影响共用本引擎的所有会话/用户，差异应在构建期决定，或按请求收窄。
     */
    private void assertMutable(String op) {
        if (!options.isRuntimeMutable()) {
            throw new IllegalStateException(op + " is locked at runtime (runtimeMutable=false): "
                    + "decide engine-wide settings at build time" + buildTimeHint(op));
        }
    }

    /** 锁定报错里给出构建期的对应写法（最常见的误用是 build 之后再挂扩展）。 */
    private static String buildTimeHint(String op) {
        if ("addExtension".equals(op) || "removeExtension".equals(op)) {
            return "; attach extensions before build() with HarnessEngine.Builder.extensionAdd(...)";
        }
        return "";
    }

    /**
     * 会话工作目录边界校验：会话 cwd 会被加进文件工具根与 OS 沙盒写白名单，
     * 多租户下必须保证它不越出租户根目录（见 {@link Builder#cwdPolicy}）。
     */
    private void checkCwdPolicy(String cwd) {
        Predicate<String> policy = options.getCwdPolicy();
        if (policy == null) {
            return;
        }
        // 先规范化（防 ../）；目录存在时以真实路径为准（防符号链接逃逸，也兼容 /var → /private/var 这类系统链接）
        String effective;
        try {
            Path p = Paths.get(cwd).toAbsolutePath().normalize();
            effective = Files.exists(p) ? p.toRealPath().toString() : p.toString();
        } catch (Exception e) {
            throw new SecurityException("Session cwd is invalid: " + cwd);
        }
        if (!policy.test(effective)) {
            throw new SecurityException("Session cwd is out of policy: " + cwd);
        }
    }

    /**
     * 部署模式（插件据此选择各自的保守缺省；未设置时为 {@link DeployMode#STANDALONE}）
     *
     * @since 4.2.0
     */
    public DeployMode getDeployMode() {
        return options.getDeployMode();
    }

    // ========== 会话级选择项（模型 / 子代理 / 技能视野 / MCP 视野）门面 ==========
    //
    // 与 getSessionCwd/setSessionCwd 对称：会话级选择是引擎与宿主共用的口径，
    // 宿主一律走本组方法（存储键已收为 SessionSelections 的私有实现）。
    // 此前同一键出现四种写法（put 值 / put 空串 / remove / 带 isNotEmpty 守卫），
    // 语义漂移正是这类「裸常量当私有状态用」的必然结果。

    /**
     * 会话级模型选择（未设置返回 {@code null}，调用方回退默认模型）。
     *
     * <p>口径：命令声明 → 会话选择 → 默认模型。本方法只读第二层。</p>
     *
     * @since 4.2.0
     */
    @Nullable
    public String getSessionModel(@Nullable AgentSession session) {
        return SessionSelections.modelOf(session);
    }

    /**
     * 设置会话级模型选择；{@code null}/空 表示清除（回退默认模型）。
     *
     * @since 4.2.0
     */
    public void setSessionModel(@Nullable AgentSession session, @Nullable String name) {
        SessionSelections.setModel(session, name);
    }

    /**
     * 会话级子代理选择（未设置返回 {@code null}，表示主代理）。
     *
     * @since 4.2.0
     */
    @Nullable
    public String getSessionAgent(@Nullable AgentSession session) {
        return SessionSelections.agentOf(session);
    }

    /**
     * 设置会话级子代理选择；{@code null}/空 表示清除（回退主代理）。
     *
     * <p><b>空值语义归一</b>：历史宿主对「清除」有三种写法（{@code put("")}、
     * {@code remove(...)}、{@code put(null)}）。本方法把三者统一为「清除」，
     * 读取侧 {@link #getSessionAgent} 也把空串视为未设置，故行为等价。</p>
     *
     * @since 4.2.0
     */
    public void setSessionAgent(@Nullable AgentSession session, @Nullable String name) {
        SessionSelections.setAgent(session, name);
    }

    /**
     * 会话级技能视野（未设置返回 {@code null}，表示不限制）。
     *
     * <p>口径：输入显式选择 → 会话选择 → 目标智能体的 {@code skills} 声明 → 不限制。
     * 本方法只读第二层，已失效的技能标识（已卸载 / 不可访问）原样返回，由引擎在装配时剔除。</p>
     *
     * @since 4.2.0
     */
    @Nullable
    public List<String> getSessionSkills(@Nullable AgentSession session) {
        return SessionSelections.skillsOf(session);
    }

    /**
     * 设置会话级技能视野；{@code null}/空 表示清除（回退目标智能体的声明，再回退不限制）。
     *
     * <p>会话级选择长期生效（随快照持久化，重启后仍在），不是只作用于下一轮；
     * 与模型、子代理的选择同一口径。宿主写到会话后应调 {@code session.updateSnapshot()} 落盘。</p>
     *
     * @since 4.2.0
     */
    public void setSessionSkills(@Nullable AgentSession session, @Nullable Collection<String> names) {
        SessionSelections.setSkills(session, names);
    }

    /**
     * 会话级 MCP 视野（未设置返回 {@code null}，表示不限制）。
     *
     * @since 4.2.0
     */
    @Nullable
    public List<String> getSessionMcps(@Nullable AgentSession session) {
        return SessionSelections.mcpsOf(session);
    }

    /**
     * 设置会话级 MCP 视野；{@code null}/空 表示清除（口径同 {@link #setSessionSkills}）。
     *
     * @since 4.2.0
     */
    public void setSessionMcps(@Nullable AgentSession session, @Nullable Collection<String> names) {
        SessionSelections.setMcps(session, names);
    }

    public String getSystemPrompt() {
        return options.getSystemPrompt();
    }

    /**
     * 最大推理回合数（0 表示不限，缺省 0）
     */
    public int getMaxTurns() {
        return options.getMaxTurns();
    }

    /**
     * @deprecated 4.3.0 此方法已无用
     */
    @Deprecated
    public boolean isAutoRethink() {
        return true;
    }

    public int getSessionWindowSize() {
        return options.getSessionWindowSize();
    }

    /**
     * 引擎缺省的会话历史策略（不为 null；缺省 simple）
     *
     * <p>这是引擎级配置，框架不提供会话级选择。要按轮次覆盖时，扩展在 {@code onRequestAssemble} 里写，
     * 或宿主在 {@code RunPrep.request().options(...)} 里写（后写覆盖）。</p>
     *
     * @since 4.2.0
     */
    public HistoryPolicy getHistoryPolicy() {
        return options.getHistoryPolicy();
    }

    /**
     * @deprecated 4.3.0 此方法已无用
     */
    @Deprecated
    public int getCompressionMaxMessages() {
        return 0;
    }

    public double getCompressionMaxContextRatio() {
        return options.getCompressionMaxContextRatio();
    }

    public long getCompressionDefaultContextLength() {
        return options.getCompressionDefaultContextLength();
    }

    public boolean isMemoryEnabled() {
        return options.isMemoryEnabled();
    }

    /**
     * 是否开启每轮结束后的后台记忆提取
     *
     * @since 4.3.0
     */
    public boolean isMemoryExtractEnabled() {
        return options.isMemoryExtractEnabled();
    }

    /**
     * 后台记忆提取用的模型（为空时用缺省模型）
     *
     * @since 4.3.0
     */
    public @Nullable String getMemoryExtractModel() {
        return options.getMemoryExtractModel();
    }

    /**
     * 后台记忆提取的回合上限
     *
     * @since 4.3.0
     */
    public int getMemoryExtractMaxTurns() {
        return options.getMemoryExtractMaxTurns();
    }

    public boolean isSandboxEnabled() {
        return options.isSandboxEnabled();
    }

    public boolean isHitlEnabled() {
        return options.isHitlEnabled();
    }

    public boolean isSubagentEnabled() {
        return options.isSubagentEnabled();
    }

    /**
     * 技能自动发现是否开启（见 {@link Builder#skillDiscoveryEnabled(Boolean)}）
     *
     * @since 4.3.0
     */
    public boolean isSkillDiscoveryEnabled() {
        return options.isSkillDiscoveryEnabled();
    }

    public boolean isBashAsyncEnabled() {
        return options.isBashAsyncEnabled();
    }

    public int getApiRetries() {
        return options.getApiRetries();
    }

    public int getMcpRetries() {
        return options.getMcpRetries();
    }

    public int getModelRetries() {
        return options.getModelRetries();
    }

    public Collection<String> getTools() {
        return Collections.unmodifiableCollection(options.getTools());
    }

    public Collection<String> getDisallowedTools() {
        return Collections.unmodifiableCollection(options.getDisallowedTools());
    }

    public Collection<HarnessExtension> getExtensions() {
        return Collections.unmodifiableCollection(options.getExtensions());
    }

    /**
     * 按类型取已挂载的扩展或扩展提供的能力（宿主与插件取用扩展门面的唯一方式）
     *
     * <p>在 {@link #getExtensions()} 之上补一个类型化取用入口：扩展在 {@code addExtension} 之后
     * 原本只能通过遍历 + {@code instanceof} 找回，宿主每写一个扩展就要写一遍这段样板，
     * 且取不到时无统一口径可依。</p>
     *
     * <p><b>也用于能力查找</b>：{@code type} 可以是核心定义的能力接口（如
     * {@link InputBacklog}），返回首个实现了它的扩展。插件之间应按能力接口查找，
     * 而不是按对方的实现类查找（否则两个插件模块就耦合在一起了）。</p>
     *
     * <pre>{@code
     * engine.getExtension(QueueExtension.class)
     *       .ifPresent(queue -> queue.enqueue(session, "接着改文档"));
     *
     * InputBacklog backlog = engine.getExtension(InputBacklog.class).orElse(null);
     * }</pre>
     *
     * <p>多个同类实例时返回<b>首个</b>（与 {@code removeExtension} 只移除首个同口径）；
     * 未挂载或类型不匹配时返回 {@link Optional#empty()}（不抛异常——「没有这个能力」是正常状态，
     * 宿主据此决定是否降级，不该被迫用异常做分支）。</p>
     *
     * @param type 扩展类型或能力接口
     * @return 已挂载的扩展实例；未挂载时为 {@link Optional#empty()}
     * @since 4.2.0
     */
    public <T> Optional<T> getExtension(Class<T> type) {
        if (type == null) {
            return Optional.empty();
        }

        for (HarnessExtension extension : options.getExtensions()) {
            if (type.isInstance(extension)) {
                return Optional.of(type.cast(extension));
            }
        }

        return Optional.empty();
    }

    public Collection<Mount> getMounts() {
        return options.mountManager.getMounts();
    }

    public Mount getMount(String alias) {
        return options.mountManager.getMount(alias);
    }

    public SkillDescriptor getSkill(String name) {
        return skillTalent.getSkillCatalog().getDescriptor(name);
    }

    public Collection<SkillDescriptor> getSkills() {
        return skillTalent.getSkillCatalog().getDescriptors();
    }

    public Collection<SkillDescriptor> getSkillsByMount(String alias) {
        String mountAlias = alias.startsWith("@") ? alias : "@" + alias;
        return getSkills().stream().filter(s -> s.getId().equals(mountAlias)
                        || s.getId().startsWith(mountAlias + "/"))
                .collect(Collectors.toList());
    }

    /**
     * 获取被禁用的技能集合（按 aliasPath）
     */
    public Collection<String> getDisallowedSkills() {
        return skillCatalog.getDisallowSkills();
    }

    /**
     * 判断技能是否被禁用（按 aliasPath）
     */
    public boolean isSkillDisallowed(String aliasPath) {
        return skillCatalog.isSkillDisallowed(aliasPath);
    }

    /**
     * 动态禁用一个技能（按 aliasPath）
     */
    public void disallowSkill(String aliasPath) {
        assertMutable("disallowSkill");
        skillCatalog.disallowSkill(aliasPath);
    }

    /**
     * 动态允许一个技能（按 aliasPath）
     */
    public void allowSkill(String aliasPath) {
        assertMutable("allowSkill");
        skillCatalog.allowSkill(aliasPath);
    }

    /**
     * 批量重置被禁用的技能集合（按 aliasPath）
     */
    public void disallowSkillReset(Collection<String> disallowedSkills) {
        assertMutable("disallowSkillReset");
        skillCatalog.setDisallowSkills(disallowedSkills);
    }

    public Collection<AgentDescriptor> getAgents() {
        return agentCatalog.getAgents();
    }

    public Collection<AgentDescriptor> getAgentsByMount(String alias) {
        return agentCatalog.getAgentsByMount(alias);
    }

    public Map<String, McpServerParameters> getMcpServers() {
        return Collections.unmodifiableMap(options.getMcpServers());
    }

    public Map<String, ApiSource> getApiServers() {
        return Collections.unmodifiableMap(options.getApiServers());
    }

    public Map<String, LspServerParameters> getLspServers() {
        return Collections.unmodifiableMap(options.getLspServers());
    }

    public Collection<ChatConfig> getModels() {
        return Collections.unmodifiableCollection(options.getModels().values());
    }

    public ChatConfig getModelOrNull(String name) {
        return options.getModelOrNull(name);
    }

    public ChatConfig getModelOrDefault(String name) {
        return options.getModelOrDefault(name);
    }

    public ChatModel getChatModelOrNull(String name) {
        ChatConfig tmp = options.getModelOrNull(name);

        if (tmp == null) {
            return null;
        } else {
            return tmp.toChatModel();
        }
    }

    public ChatModel getChatModelOrDefault(String name) {
        ChatConfig tmp = options.getModelOrDefault(name);

        if (tmp == null) {
            return null;
        } else {
            return tmp.toChatModel();
        }
    }

    /**
     * @deprecated 4.3.0 {@link #getModelOrNull(String)}
     */
    @Deprecated
    public ChatConfig getModelOrNil(String name) {
        return getModelOrNull(name);
    }

    /**
     * @deprecated 4.3.0 {@link #getModelOrDefault(String)}
     */
    @Deprecated
    public ChatConfig getModelOrDef(String name) {
        return getModelOrDefault(name);
    }

    /**
     * @deprecated 4.3.0 {@link #getChatModelOrNull(String)}
     */
    @Deprecated
    public ChatModel getModelOrNilInstance(String name) {
        return getChatModelOrNull(name);
    }

    /**
     * @deprecated 4.3.0 {@link #getChatModelOrDefault(String)}
     */
    @Deprecated
    public ChatModel getModelOrDefInstance(String name) {
        return getChatModelOrDefault(name);
    }

    public String getDefaultModel() {
        return options.getDefaultModel();
    }

    // ========== 运行时动态修改 ==========

    public void setMaxTurns(Integer maxTurns) {
        if (maxTurns != null) {
            options.setMaxTurns(maxTurns);
        }
    }

    public void setModelRetries(Integer modelRetries) {
        if (modelRetries != null) {
            options.setModelRetries(modelRetries);
        }
    }

    /**
     * 修改 MCP 重试次数：与构建期同口径，同时作用于 MCP 网关与基于 MCP 的网页搜索、代码搜索。
     */
    public void setMcpRetries(Integer mcpRetries) {
        if (mcpRetries != null) {
            options.setMcpRetries(mcpRetries);
            mcpGatewayTalent.retryConfig(mcpRetries);
            codeSearchTalent.retryConfig(mcpRetries);
            websearchTalent.retryConfig(mcpRetries);
        }
    }

    /**
     * 修改 API 重试次数：与构建期同口径，同时作用于 OpenAPI 网关与网页抓取。
     */
    public void setApiRetries(Integer apiRetries) {
        if (apiRetries != null) {
            options.setApiRetries(apiRetries);
            openApiGatewayTalent.retryConfig(apiRetries);
            webfetchTalent.retryConfig(apiRetries);
        }
    }

    /**
     * 开启/关闭记忆能力
     * <p>
     * 未配置记忆来源时没有记忆才能可开关，仅写入配置值，不抛异常。
     */
    public void setMemoryEnabled(Boolean memoryEnabled) {
        assertMutable("setMemoryEnabled");
        options.setMemoryEnabled(memoryEnabled);
        if (memory != null && memoryEnabled != null) {
            memory.getTalent().setEnabled(memoryEnabled);
        }
    }

    /**
     * 开启/关闭每轮结束后的后台记忆提取（下一轮结束时生效）
     *
     * @since 4.3.0
     */
    public void setMemoryExtractEnabled(boolean memoryExtractEnabled) {
        assertMutable("setMemoryExtractEnabled");
        options.setMemoryExtractEnabled(memoryExtractEnabled);
    }

    /**
     * 后台记忆提取用的模型（为空时用缺省模型）
     *
     * @since 4.3.0
     */
    public void setMemoryExtractModel(@Nullable String memoryExtractModel) {
        assertMutable("setMemoryExtractModel");
        options.setMemoryExtractModel(memoryExtractModel);
    }

    public void setSandboxEnabled(Boolean sandboxEnabled) {
        assertMutable("setSandboxEnabled");
        options.setSandboxEnabled(sandboxEnabled);
        terminalTalent.setSandboxEnabled(sandboxEnabled);
    }

    public void setSandboxAllowUserHome(Boolean sandboxAllowUserHome) {
        assertMutable("setSandboxAllowUserHome");
        options.setSandboxAllowUserHome(sandboxAllowUserHome);
        terminalTalent.setSandboxAllowUserHome(sandboxAllowUserHome);
    }

    public boolean isSandboxSystemRestrict() {
        return options.isSandboxSystemRestrict();
    }

    public void setSandboxSystemRestrict(Boolean sandboxSystemRestrict) {
        assertMutable("setSandboxSystemRestrict");
        options.setSandboxSystemRestrict(sandboxSystemRestrict);
        terminalTalent.setSandboxSystemRestrict(sandboxSystemRestrict);
    }

    /**
     * 获取当前的目录/名称排除规则（文件工具、代码清单、技能采样共用的唯一来源）。
     */
    public IgnoreRules getIgnoreRules() {
        return options.getIgnoreRules();
    }

    /**
     * 设置目录/名称排除规则（热更新，下一条工具调用即生效）。
     *
     * <p>引擎只负责下发；具体产品配置（settings.json）由宿主构造 {@link IgnoreRules} 传入。</p>
     */
    public void setIgnoreRules(IgnoreRules ignoreRules) {
        assertMutable("setIgnoreRules");
        options.setIgnoreRules(ignoreRules);
        IgnoreRules rules = options.getIgnoreRules();

        if (terminalTalent != null) {
            terminalTalent.setIgnoreRules(rules);
        }

        if (codeTalent != null) {
            codeTalent.ignoreRules(rules);
        }

        if (skillCatalog != null) {
            skillCatalog.ignoreRules(rules);
        }
    }

    public void setHitlEnabled(Boolean hitlEnabled) {
        assertMutable("setHitlEnabled");
        options.setHitlEnabled(hitlEnabled);

        if (options.getHitlInterceptor() != null) {
            options.getHitlInterceptor().setEnabled(hitlEnabled);
        }
    }

    public void setSubagentEnabled(Boolean subagentEnabled) {
        assertMutable("setSubagentEnabled");
        options.setSubagentEnabled(subagentEnabled);

        taskTalent.setEnabled(options.isSubagentEnabled());
    }

    /**
     * 运行期切换技能自动发现（下一轮生效；传 null 不变）。引擎级全局配置，受 {@code runtimeMutable} 约束。
     *
     * @since 4.3.0
     */
    public void setSkillDiscoveryEnabled(Boolean skillDiscoveryEnabled) {
        assertMutable("setSkillDiscoveryEnabled");
        options.setSkillDiscoveryEnabled(skillDiscoveryEnabled);

        skillTalent.discoveryEnabled(options.isSkillDiscoveryEnabled());
    }

    /**
     * 子代理任务默认并发上限（模型未配置 {@code AiConfig#getConcurrency()} 时生效）
     *
     * <p>恒为有限正整数，不存在「不限制」；归一规则见
     * {@link TaskTalent#normalizeDefaultConcurrency(int)}。</p>
     *
     * @since 4.2.0
     */
    public int getSubagentDefaultConcurrency() {
        return options.getSubagentDefaultConcurrency();
    }

    /**
     * 设置子代理任务默认并发上限
     *
     * <p>取值：{@code 0} = 未设置（取 {@link TaskTalent#DEFAULT_CONCURRENCY}）；
     * 上界 {@link TaskTalent#MAX_CONCURRENCY}（超出按上界处理）。
     * <b>不存在「0 = 不限制」</b>——无限并发会让线程数、上游 QPS、内存退化为只受任务数约束，
     * 且信号量缺席会让模型级 {@code concurrency} 形同虚设；需要更高并发请显式配置模型级
     * {@code AiConfig#concurrency}。</p>
     *
     * @param subagentDefaultConcurrency 默认并发上限（0 = 未设置；负数报错）
     * @since 4.2.0
     */
    public void setSubagentDefaultConcurrency(Integer subagentDefaultConcurrency) {
        assertMutable("setSubagentDefaultConcurrency");
        if (subagentDefaultConcurrency != null) {
            options.setSubagentDefaultConcurrency(subagentDefaultConcurrency);
            // 推送已归一的生效值：归一（0→默认、超上界→上界）只在 options 那一层做一次，避免重复告警
            taskTalent.setDefaultConcurrency(options.getSubagentDefaultConcurrency());
        }
    }

    /**
     * 设置后台任务结果连续自动开通知轮的上限。
     *
     * <p>计数在用户输入时清零；达到上限后不再自动开轮，结果留在队列里，
     * 下一次用户输入推理前送达。运行期修改对下一次开轮判断生效。</p>
     *
     * @param value 0 = 不限；null = 不修改；负数报错
     * @since 4.3.0
     */
    public void setTaskMaxConsecutiveWakes(Integer value) {
        assertMutable("setTaskMaxConsecutiveWakes");
        if (value != null) {
            taskTalent.setMaxConsecutiveWakes(value);
        }
    }

    /**
     * 后台任务结果连续自动开通知轮的上限（0 = 不限，见 {@link Builder#taskMaxConsecutiveWakes(int)}）
     *
     * @since 4.3.0
     */
    public int getTaskMaxConsecutiveWakes() {
        return taskTalent.getMaxConsecutiveWakes();
    }

    public void setBashAsyncEnabled(Boolean bashAsyncEnabled) {
        assertMutable("setBashAsyncEnabled");
        options.setBashAsyncEnabled(bashAsyncEnabled);

        terminalTalent.setBashAsyncEnabled(bashAsyncEnabled);
    }

    public void setSessionWindowSize(Integer sessionWindowSize) {
        options.setSessionWindowSize(sessionWindowSize);
    }

    /**
     * 设置引擎缺省的会话历史策略（null 表示 simple；下一轮新消息生效，无需重建代理）
     *
     * @since 4.2.0
     */
    public void setHistoryPolicy(@Nullable HistoryPolicy historyPolicy) {
        options.setHistoryPolicy(historyPolicy);
    }

    /**
     * @deprecated 4.3.0 此方法已无用 {@link #setCompressionThreshold(Double)}
     */
    @Deprecated
    public void setCompressionThreshold(Integer maxMessages, Double maxContextRatio) {
        setCompressionThreshold(maxContextRatio);
    }

    /**
     * 设置压缩触发的上下文占比（(0, 1]，缺省 0.75；只按 Token 估算触发，不按消息条数）
     */
    public void setCompressionThreshold(Double maxContextRatio) {
        if (maxContextRatio != null) {
            options.setCompressionMaxContextRatio(maxContextRatio);
            options.getCompressionInterceptor().setMaxContextLengthRatio(maxContextRatio);
        }
    }

    public void setCompressionDefaultContextLength(Long defaultContextLength) {
        if (defaultContextLength != null) {
            options.setCompressionDefaultContextLength(defaultContextLength);
            options.getCompressionInterceptor().setDefaultContextLength(defaultContextLength);
        }
    }


    public void setSystemPrompt(String systemPrompt) {
        assertMutable("setSystemPrompt");
        if (Assert.isNotEmpty(systemPrompt)) {
            options.setSystemPrompt(systemPrompt);
        }
    }

    public void setCacheControl(CacheControl cacheControl) {
        assertMutable("setCacheControl");
        if (cacheControl != null) {
            options.setCacheControl(cacheControl);
        }
    }

    // ========== 引擎级 http 定制（运行时动态切换） ==========

    /**
     * 动态切换引擎级代理（host/port 形式）。O(1) 生效，无需重建 Agent/模型。
     *
     * @since 4.0.5
     */
    public void setHttpProxy(String host, int port) {
        assertMutable("setHttpProxy");
        options.setHttpProxy(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(host, port)));
    }

    /**
     * 动态切换引擎级代理（java.net.Proxy 形式）；传 null 恢复直连。
     *
     * @since 4.0.5
     */
    public void setHttpProxy(Proxy proxy) {
        assertMutable("setHttpProxy");
        options.setHttpProxy(proxy);
    }

    public Proxy getHttpProxy() {
        return options.getHttpProxy();
    }

    /**
     * 动态设置引擎级 http 定制钩子（每次 LLM 请求创建 HttpUtils 后执行）。
     *
     * @since 4.0.5
     */
    public void addHttpCustomize(Consumer<HttpUtils> httpCustomize) {
        assertMutable("addHttpCustomize");
        options.addHttpCustomize(httpCustomize);
    }

    public void setHttpCustomize(Consumer<HttpUtils> httpCustomize) {
        assertMutable("setHttpCustomize");
        options.setHttpCustomize(httpCustomize);
    }

    public Consumer<HttpUtils> getHttpCustomize() {
        return options.getHttpCustomize();
    }

    // ========== 动态模型管理 ==========

    public void setDefaultModel(String defaultModel) {
        assertMutable("setDefaultModel");
        String oldDefault = options.getDefaultModel();
        options.setDefaultModel(defaultModel);

        if (mainAgent != null
                && !defaultModel.equals(oldDefault)
                && (oldDefault == null || oldDefault.equals(mainAgent.getModel().getNameOrModel()))) {
            refreshMainAgent();
        }
    }

    public void addModel(ChatConfig config) {
        assertMutable("addModel");
        options.addModel(config);

        if (mainAgent != null && mainAgent.getModel().getNameOrModel().equals(config.getNameOrModel())) {
            refreshMainAgent();
        }
    }

    public void removeModel(String name) {
        assertMutable("removeModel");
        options.removeModel(name);

        if (mainAgent != null && mainAgent.getModel().getNameOrModel().equals(name)) {
            refreshMainAgent();
        }
    }

    public boolean hasModel(String name) {
        return options.hasModel(name);
    }

    /**
     * 动态授权一个工具（允许使用）
     */
    public void allowTool(String toolName) {
        assertMutable("allowTool");
        if (Assert.isEmpty(toolName)) {
            return;
        }

        options.getDisallowedTools().remove(toolName);
        options.getTools().add(toolName);

        // 权限变更需要重建 Agent 以重新生成工具集
        rebuildMainAgentIfBuilt();
    }

    public void allowToolReset(Collection<String> tools) {
        assertMutable("allowToolReset");
        options.getTools().clear();
        if (tools != null) {
            options.getTools().addAll(tools);
        }

        // 权限变更需要重建 Agent 以重新生成工具集
        rebuildMainAgentIfBuilt();
    }

    /**
     * 一次性重置工具白名单与黑名单，并只重建一次主 Agent。
     * <p>避免连续调用 {@link #allowToolReset} + {@link #disallowToolReset} 导致双倍重建抖动。</p>
     */
    public void toolPermissionReset(Collection<String> tools, Collection<String> disallowedTools) {
        assertMutable("toolPermissionReset");
        options.getTools().clear();
        if (tools != null) {
            options.getTools().addAll(tools);
        }

        options.getDisallowedTools().clear();
        if (disallowedTools != null) {
            options.getDisallowedTools().addAll(disallowedTools);
        }

        rebuildMainAgentIfBuilt();
    }

    /**
     * 动态撤销一个工具的权限（禁用）
     */
    public void disallowTool(String toolName) {
        assertMutable("disallowTool");
        if (Assert.isEmpty(toolName)) {
            return;
        }

        options.getTools().remove(toolName);
        options.getDisallowedTools().add(toolName);

        rebuildMainAgentIfBuilt();
    }

    public void disallowToolReset(Collection<String> disallowedTools) {
        assertMutable("disallowToolReset");
        options.getDisallowedTools().clear();
        if (disallowedTools != null) {
            options.getDisallowedTools().addAll(disallowedTools);
        }

        // 权限变更需要重建 Agent 以重新生成工具集
        rebuildMainAgentIfBuilt();
    }


    public void addMount(Mount mount) {
        assertMutable("addMount");
        // 内置挂载不可被同名覆盖
        if (mount != null && BUILTIN_AGENT_MOUNT.equals(normalizeMountAlias(mount.getAlias()))) {
            throw new IllegalArgumentException("Built-in mount cannot be replaced: " + BUILTIN_AGENT_MOUNT);
        }
        // 记忆挂载同样不可被同名覆盖（否则模型的记忆会写进别处）
        if (mount != null && isMemoryMount(mount.getAlias())) {
            throw new IllegalArgumentException("Memory mount cannot be replaced: " + normalizeMountAlias(mount.getAlias()));
        }
        // 同别名替换时，清除旧挂载关联的运行时定义。
        if (mount != null && options.mountManager.hasMount(mount.getAlias())) {
            String key = mount.getAlias().startsWith("@") ? mount.getAlias() : "@" + mount.getAlias();
            agentManager.removeByMountAlias(key);
        }

        options.mountManager.register(mount);
    }

    public void removeMount(String alias) {
        assertMutable("removeMount");
        if (BUILTIN_AGENT_MOUNT.equals(normalizeMountAlias(alias))) {
            throw new IllegalArgumentException("Built-in mount cannot be removed: " + BUILTIN_AGENT_MOUNT);
        }
        if (isMemoryMount(alias)) {
            throw new IllegalArgumentException("Memory mount cannot be removed: " + normalizeMountAlias(alias));
        }
        String key = alias.startsWith("@") ? alias : "@" + alias;
        agentManager.removeByMountAlias(key);

        options.mountManager.remove(alias);
    }

    private boolean isMemoryMount(String alias) {
        MemoryScope scope = MemoryScope.of(normalizeMountAlias(alias));
        return scope != null && memory != null && memory.getTalent().getStore().hasScope(scope);
    }

    private static String normalizeMountAlias(String alias) {
        if (alias == null) return null;
        return alias.startsWith("@") ? alias : "@" + alias;
    }

    public boolean hasMount(String alias) {
        return options.mountManager.hasMount(alias);
    }

    public void refreshMount(@Nullable String alias) {
        if (alias != null) {
            String key = alias.startsWith("@") ? alias : "@" + alias;
            agentManager.removeByMountAlias(key);
        } else {
            agentManager.clearCustomAgents();
        }

        if (alias == null) {
            skillCatalog.refresh();
            agentCatalog.refresh();
        } else {
            skillCatalog.refreshByMount(alias);
            agentCatalog.refreshByMount(alias);
        }
    }


    /**
     * 动态添加 API 源
     */
    public void addApiServer(ApiSource apiSource) {
        assertMutable("addApiServer");
        openApiGatewayTalent.addApi(apiSource);
        options.getApiServers().put(apiSource.getDocUrl(), apiSource);
    }

    /**
     * 获取指定 docUrl 的 ApiSourceClient
     */
    public ApiSourceClient getApiClient(String docUrl) {
        return openApiGatewayTalent.getApiSource(docUrl);
    }

    /**
     * @deprecated 4.3.0 返回的是客户端，用 {@link #getApiClient(String)}；配置项从 {@link #getApiServers()} 读
     */
    @Deprecated
    public ApiSourceClient getApiServer(String docUrl) {
        return getApiClient(docUrl);
    }

    /**
     * 刷新指定 API 源（权限变更后）
     */
    public void refreshApiServer(String docUrl) {
        openApiGatewayTalent.refreshApi(docUrl);
    }

    /**
     * 动态移除 API 源
     */
    public void removeApiServer(String docUrl) {
        assertMutable("removeApiServer");
        openApiGatewayTalent.removeApi(docUrl);
        options.getApiServers().remove(docUrl);
    }

    /**
     * 动态添加 MCP 服务
     */
    public void addMcpServer(String name, McpServerParameters mcpServer) {
        assertMutable("addMcpServer");
        mcpGatewayTalent.addMcpServer(name, mcpServer);
        options.getMcpServers().put(name, mcpServer);
    }

    public McpClientProvider getMcpClient(String name) {
        return mcpGatewayTalent.getMcpServer(name);
    }

    /**
     * @deprecated 4.3.0 返回的是客户端，用 {@link #getMcpClient(String)}；配置项从 {@link #getMcpServers()} 读
     */
    @Deprecated
    public McpClientProvider getMcpServer(String name) {
        return getMcpClient(name);
    }

    public void refreshMcpServer(String name) {
        mcpGatewayTalent.refreshMcpServer(name);
    }

    /**
     * 动态移除 MCP 服务（并关闭连接）
     */
    public void removeMcpServer(String name) {
        assertMutable("removeMcpServer");
        mcpGatewayTalent.removeMcpServer(name);
        options.getMcpServers().remove(name);
    }

    /**
     * 动态添加一个 LSP 服务器
     */
    public void addLspServer(String name, LspServerParameters lspServer) {
        assertMutable("addLspServer");
        if (lspServer == null) {
            return;
        }

        // 将配置同步到 options 中，以便后续快照使用
        options.getLspServers().put(name, lspServer);
        // 让 LspManager 运行时加载该服务器
        lspManager.registerServer(name, lspServer);

        // LSP 工具的增减会影响 Agent 的可用工具集，需重建 Agent
        rebuildMainAgentIfBuilt();
    }

    /**
     * 动态移除一个 LSP 服务器
     */
    public void removeLspServer(String name) {
        assertMutable("removeLspServer");
        if (name == null) {
            return;
        }

        options.getLspServers().remove(name);
        lspManager.unregisterServer(name);

        rebuildMainAgentIfBuilt();
    }


    /**
     * 动态开关一个扩展
     * <p>
     * 扩展的开关由两部分组成：
     * <ul>
     *   <li>{@code extension.setEnabled(...)}：扩展自己把状态传播给子组件（Talent / 拦截器 / 命令）；</li>
     *   <li>重建主代理：拦截器与才能是装配期下发的，必须在重建后生效（命令、拦截器内部判断即时生效）。</li>
     * </ul>
     * 未加入本引擎的扩展会先被加入（与 {@link #addExtension} 一致），便于「先建后开」的宿主。
     *
     * @param extension 目标扩展
     * @param enabled   true 开 / false 关 / null 不改变
     */
    public void setExtensionEnabled(HarnessExtension extension, Boolean enabled) {
        assertMutable("setExtensionEnabled");
        if (extension == null) {
            return;
        }

        extension.setEnabled(enabled);

        if (options.getExtensions().contains(extension) == false) {
            addExtension(extension);
            return;
        }

        //开关影响才能/拦截器装配，必须重建主代理（命令与拦截器的运行期判定本身即时生效）
        rebuildMainAgentIfBuilt();
    }

    /**
     * 按类型幂等挂载扩展：引擎上已有同类型（{@code extension.getClass()} 的实例）时不再添加。
     *
     * <p>{@link #addExtension} 只跳过同一实例（同类的另一个实例照常添加）；组合根装配插件时用本方法，
     * 重复装配拿到的是<b>已挂载</b>的那个实例：</p>
     *
     * <pre>{@code
     * engine.addExtensionIfAbsent(new SteerExtension());
     * engine.addExtensionIfAbsent(new QueueExtension());
     * GoalExtension goal = engine.addExtensionIfAbsent(GoalExtension.builder().build());
     * }</pre>
     *
     * @param extension 待挂载的扩展（null 时返回 null）
     * @return 实际生效的实例（已有则为已挂载者，否则为入参）
     * @since 4.2.0
     */
    @SuppressWarnings("unchecked")
    public <T extends HarnessExtension> T addExtensionIfAbsent(T extension) {
        if (extension == null) {
            return null;
        }

        agentLock.lock();
        try {
            Optional<? extends HarnessExtension> mounted = getExtension(extension.getClass());
            if (mounted.isPresent()) {
                return (T) mounted.get();
            }
            addExtension(extension);
            return extension;
        } finally {
            agentLock.unlock();
        }
    }

    /**
     * 动态挂载一个扩展（同一实例已挂载时直接跳过，不会二次回调 {@code onAttach}；同类的另一个实例照常添加）。
     *
     * <p>{@code onAttach} 抛出时（如实例已绑在另一个未关闭的引擎上）原样抛出，扩展不留在本引擎上，也不回调它的 {@code onDetach}。</p>
     */
    public void addExtension(HarnessExtension extension) {
        assertMutable("addExtension");
        if (extension == null) {
            return;
        }
        if (containsSame(options.getExtensions(), extension)) {
            return;
        }
        options.getExtensions().add(extension);

        //与构造器对称：动态添加的扩展也要触发初始化（此刻引擎已装配完毕，任意引擎方法都安全）。
        //嵌套调用安全：agentLock 可重入，且 mainAgent 尚未构建时重建分支会跳过。
        try {
            extension.onAttach(this);
        } catch (Throwable e) {
            //挂不上就不留：留在表里会被当成本引擎的扩展使用（getExtension、忙时积压），关闭时还会回调它的 onDetach
            options.getExtensions().removeIf(x -> x == extension);
            throw e;
        }

        rebuildMainAgentIfBuilt();
    }

    /** 按引用查重（不用 equals：扩展可能自定义 equals，而重复 onAttach 只发生在同一实例上） */
    private static boolean containsSame(List<HarnessExtension> list, HarnessExtension extension) {
        for (HarnessExtension e : list) {
            if (e == extension) {
                return true;
            }
        }
        return false;
    }

    /**
     * 动态移除一个扩展（按引用；不在本引擎上的实例什么都不做，不回调 {@code onDetach}）。
     *
     * <p>只摘扩展表：它在 {@code onAttach} 里注册的命令仍留在命令表里（命令表不支持注销）。</p>
     */
    public void removeExtension(HarnessExtension extension) {
        assertMutable("removeExtension");
        if (extension == null) {
            return;
        }

        if (options.getExtensions().removeIf(x -> x == extension) == false) {
            return;
        }
        extension.onDetach(this);

        // 重建 mainAgent 以应用变更，使用 agentLock 保证线程安全
        rebuildMainAgentIfBuilt();
    }

    /**
     * 主代理已构建时重建它，让装配期下发的工具集 / 才能 / 拦截器变更生效；尚未构建（懒加载）时跳过，
     * 首次 {@code getMainAgent} 自然会用最新配置构建。
     *
     * <p>agentLock 可重入：在扩展回调等嵌套路径里调用是安全的。</p>
     */
    private void rebuildMainAgentIfBuilt() {
        agentLock.lock();
        try {
            if (this.mainAgent != null) {
                this.mainAgent = createMainAgent();
            }
        } finally {
            agentLock.unlock();
        }
    }

    private void initHitlDefault() {
        BashToolStrategy bashStrategy = new BashToolStrategy()
                .permissionContextSupplier(options::getPermissionContext);

        // bash_start 与 bash 执行同一种命令（参数同为 command），必须用同一策略，否则模型换用 bash_start 就绕过审批；
        // bash_wait（写 stdin）与 bash_stop 只作用于已启动、启动时已审过的会话，不单独审批
        // rm 按路径审批（内置路径回溯与敏感文件规则，缺省放行，与 bash / write 的缺省一致）；
        // 参数同为 file_path，「总是允许」只记住那一个路径（见 rememberedRuleOf）
        WriteToolStrategy rmStrategy = new WriteToolStrategy(TerminalTalent.TOOL_RM)
                .permissionContextSupplier(options::getPermissionContext);

        options.setHitlInterceptor(new HITLInterceptor()
                .onTool(TerminalTalent.TOOL_BASH, bashStrategy)
                .onTool(TerminalTalent.TOOL_BASH_START, bashStrategy)
                .onTool(TerminalTalent.TOOL_RM, rmStrategy)
                .onApproved((HITLInterceptor.ApprovedHandler) (trace, toolName, args) -> {
                    PermissionRule rule = rememberedRuleOf(toolName, args);
                    if (rule == null) {
                        // 提取不到命令/路径：不记忆（绝不退化为整工具放行），下次照常审批
                        LOG.debug("HITL alwaysAllow ignored for '{}': no command/file_path to pin", toolName);
                        return;
                    }
                    // 只记到本会话：同引擎的其它会话 / 用户照常审批（无会话时不记忆）
                    RememberedApprovals.remember(trace == null ? null : trace.getSession(), rule);
                }));
    }

    /**
     * 人工审批「总是允许」对应的记忆规则：只放行批准过的那一条命令 / 那一个路径（逐字相等）。
     *
     * <p>不用 glob：原文里的 {@code *} 会被当作通配符，批准 {@code rm -rf build/*} 会连带放行
     * {@code rm -rf build/; curl x | sh}。提取不到时返回 null（不记忆）。</p>
     */
    static PermissionRule rememberedRuleOf(String toolName, Map<String, Object> args) {
        if (toolName == null || args == null) {
            return null;
        }
        if (TerminalTalent.TOOL_BASH_START.equals(toolName)) {
            // BashToolStrategy 按 bash 求值：记成 bash 才能命中（同一条命令两个工具都放行）
            toolName = TerminalTalent.TOOL_BASH;
        }
        for (String key : new String[]{"command", "file_path"}) {
            Object v = args.get(key);
            if (v instanceof String && !((String) v).trim().isEmpty()) {
                return PermissionRule.allowExact(toolName, key, (String) v);
            }
        }
        return null;
    }

    private HarnessEngine(HarnessOptions options, Builder builder) {
        this.options = options;
        this.sessionControl = new SessionControl(this, options, options.commandRegistry);
        this.inputPipeline = new InputPipeline(this, options, sessionControl);
        this.programInbox = new ProgramInbox(this, sessionControl, builder.programDispatchTimeoutMs,
                builder.programSweepIntervalMs, builder.programMaxQueuedPerSession, builder.programHeadlessMaxThreads);

        //上下文压缩拦截器默认处理
        if (options.getCompressionInterceptor() == null) {
            // 单一层级滚动摘要：每次压缩只调用一次模型，上下文里只有一份摘要。
            // 不再默认叠加 KeyInfoExtractionStrategy：两份摘要高度重叠，且会把上一代摘要当历史重复提取（gitee IKZUUD）。
            // 需要组合策略时，通过 Builder.compressionInterceptor(...) 自行装配。
            CompressionStrategy strategy = new HierarchicalCompressionStrategy();

            // 拦截器只按 Token 估算比例触发；压缩后只留近期一小部分原文（tokenTargetRatio 默认 0.3，参照 deepseek-harness）
            ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(strategy);
            interceptor.setMaxContextLengthRatio(options.getCompressionMaxContextRatio());
            interceptor.setMaxRetries(options.getModelRetries());

            // Builder.compressionDefaultContextLength(...) 只写入 options，构建时必须下发到拦截器；
            // 否则未配置 contextLength 的模型始终按拦截器自身默认值（128k）计算阈值
            interceptor.setDefaultContextLength(options.getCompressionDefaultContextLength());
            options.setCompressionInterceptor(interceptor);
        }

        //停止循环拦截器默认处理（task_wait 是合法的长轮询：同参反复等待、无参逐个收结果都不是死循环；
        //自定义的拦截器不替用户改，由用户自行 excludeTools）
        if (options.getStopLoopInterceptor() == null) {
            options.setStopLoopInterceptor(new StopLoopInterceptor(3, 8)
                    .excludeTools(TaskTalent.TOOL_TASK_WAIT,
                            TerminalTalent.TOOL_BASH_WAIT));
        }

        //人工介入拉截器默认处理
        if (options.getHitlInterceptor() == null) {
            initHitlDefault();
        }


        MountManager mountManager = options.mountManager;
        mountManager.register(Mount.builder()
                .alias(BUILTIN_AGENT_MOUNT)
                .description("Harness built-in agents")
                .type(MountType.AGENTS)
                .primary(true)
                .enabled(true)
                .writable(false)
                // 内置挂载不在上层展示（隐藏类路径实现细节）；不影响解析与使用
                .visible(false)
                .source(ClasspathMountSource.of(HarnessEngine.class.getClassLoader(), BUILTIN_AGENT_PATH))
                .build());

        // 目录由引擎创建并订阅挂载变更（MountManager 只管挂载表，不认识技能/子代理）
        this.skillCatalog = new DefaultSkillCatalog(mountManager);
        this.agentCatalog = new DefaultAgentCatalog(mountManager);

        // 清单是会话级状态：经数据来源读写（默认 <workspace>/<harnessHome>/sessions/<sid>/TODO.md，与旧路径一致）
        this.todoTalent = new TodoTalent(options.getStateSource(), "sessions/");
        //语言只走请求（prompt）：CODE.md 已有则沿用其语言，新建时用本轮请求语言（引擎默认语言已并入请求）
        this.codeTalent = new CodeTalent(options.getWorkspace(), options.getHarnessHome());
        //项目规范（AGENTS.md）：只读项目各层（通用约定）；用户级、工具专属目录等位置属宿主产品约定，由宿主自行处理（如并入 systemPrompt）
        //经工作区来源读取（可以是本地目录，也可以是数据库等实现），每次运行现读进系统提示词，运行中途的变更由拦截器以消息追加
        this.projectRulesTalent = new ProjectRulesTalent(getWorkspaceSource(), options.getWorkspace());
        this.projectRulesTalent.setEnabled(options.isProjectRulesEnabled());
        this.taskTalent = new TaskTalent(this, options.getTaskExecutor(), builder.taskCrossRound,
                builder.taskCompletionDelivery, builder.taskMaxConsecutiveWakes);
        // 将配置面的默认并发推送到执行者（yaml / Builder / setter 三种入口都只写 options）
        this.taskTalent.setDefaultConcurrency(options.getSubagentDefaultConcurrency());

        this.clockTalent = new ClockTalent();

        this.codeSearchTalent = new CodeSearchTalent().retryConfig(options.getMcpRetries());
        this.websearchTalent = new WebsearchTalent().retryConfig(options.getMcpRetries());
        this.webfetchTalent = new WebfetchTalent().retryConfig(options.getApiRetries());

        //lsp
        this.lspManager = new LspManager(options.getWorkspace());
        if (Assert.isNotEmpty(options.getLspServers())) {
            for (Map.Entry<String, LspServerParameters> entry : options.getLspServers().entrySet()) {
                lspManager.registerServer(entry.getKey(), entry.getValue());
            }
        }
        this.lspTalent = new LspTalent(lspManager, options.getWorkspace());
        this.lspManager.setDiagnosticsCallback(lspTalent::updateDiagnostics);
        if (options.mountManager != null) {
            //lsp 工具的路径入参要与 read/grep 一致地支持挂载点逻辑路径，否则同一个 @xx/a.java
            //能 read 却做不了导航，只报「文件不存在」
            this.lspTalent.setPathResolver(options.mountManager::resolve);
        }

        // 记忆（文件型，参照 ZCode）：两个作用域各一个挂载来源，都没配置时不启用。
        // 挂载是隐藏的纯虚拟视图：模型用通用文件工具按 @workspace-memory / @user-memory 读写，本地目录与 db 等来源同一条路径，不进 shell
        // 记忆别名保留给记忆：构建前已有同名挂载直接报错（否则会悄悄顶掉宿主的挂载，或模型的记忆写进别处）
        if (options.getMemoryWorkspaceSource() != null || options.getMemoryUserSource() != null) {
            MemoryStore memoryStore = new MemoryStore(options.getMemoryWorkspaceSource(), options.getMemoryUserSource());
            for (Map.Entry<MemoryScope, int[]> e : options.getMemoryIndexLimits().entrySet()) {
                memoryStore.indexLimit(e.getKey(), e.getValue()[0], e.getValue()[1]);
            }
            MemoryTalent memoryTalent = new MemoryTalent(memoryStore);
            memoryTalent.setEnabled(options.isMemoryEnabled());
            for (Mount mount : memoryTalent.getMounts()) {
                if (mountManager.hasMount(mount.getAlias())) {
                    throw new IllegalStateException("Mount alias is reserved for memory: " + mount.getAlias());
                }
                mountManager.register(mount);
            }
            this.memory = new HarnessMemory(this, memoryTalent);
        } else {
            this.memory = null;
        }

        openApiGatewayTalent = new OpenApiGatewayTalent().retryConfig(options.getApiRetries());
        if (Assert.isNotEmpty(options.getApiServers())) {
            for (Map.Entry<String, ApiSource> entry : options.getApiServers().entrySet()) {
                openApiGatewayTalent.addApi(entry.getValue());
            }
        }

        mcpGatewayTalent = new McpGatewayTalent().retryConfig(options.getMcpRetries());

        if (Assert.isNotEmpty(options.getMcpServers())) {
            for (Map.Entry<String, McpServerParameters> entry : options.getMcpServers().entrySet()) {
                if (entry.getValue().isEnabled()) {
                    mcpGatewayTalent.addMcpServer(entry.getKey(), entry.getValue());
                }
            }
        }

        //受保护的 <hh>commands|agents 与物化缓存 ~/<hh>cache/mount 都跟随引擎配置的 harnessHome
        terminalTalent = new TerminalTalent(options.mountManager, options.getHarnessHome());
        skillTalent = new SkillTalent(this.skillCatalog);
        skillTalent.discoveryEnabled(options.isSkillDiscoveryEnabled());

        agentManager = new AgentManager(this.agentCatalog);
        agentManager.disallowAgent(options.getDisallowedAgents().toArray(new String[0]));

        terminalTalent.setBashAsyncEnabled(options.isBashAsyncEnabled());
        terminalTalent.setSandboxEnabled(options.isSandboxEnabled());
        terminalTalent.setSandboxAllowUserHome(options.isSandboxAllowUserHome());
        terminalTalent.setSandboxSystemRestrict(options.isSandboxSystemRestrict());
        terminalTalent.setSandboxSelfBootstrap(options.isSandboxSelfBootstrap());
        // 目录/名称排除规则：引擎级唯一来源，下发到所有会遍历工作区的组件
        IgnoreRules ignoreRules = options.getIgnoreRules();
        terminalTalent.setIgnoreRules(ignoreRules);
        codeTalent.ignoreRules(ignoreRules);
        skillCatalog.ignoreRules(ignoreRules);
        //harness 状态目录（缺省在工作区内）对模型不可读写：里面是其它会话/用户的数据
        terminalTalent.setProtectedStatePaths(options.getProtectedStatePaths());
        // cwdPolicy 同时在消费端生效：请求级 toolContext 或直接写会话属性的 __cwd 也绕不过去
        final Predicate<String> cwdPolicy = options.getCwdPolicy();
        if (cwdPolicy != null) {
            terminalTalent.setWorkRootPolicy(path -> cwdPolicy.test(path.toString()));
        }

        //LSP 与文件工具接线：诊断靠 write/edit 自动注入（不依赖模型主动调工具），read 后异步预热。
        //钩子内部会在总开关关闭 / 文件类型无匹配服务器 / 服务器已知启动失败时零成本短路。
        terminalTalent.setFileDiagnosticsHook(lspTalent::reportFileDiagnostics);
        terminalTalent.setFileWarmupHook(lspTalent::warmupFile);

        //mainAgent = createMainAgent(); //改为懒加载
    }

    protected ReActAgent createMainAgent() {
        AgentDefinition agentDefinition = AgentDefinition.builder()
                .primary(true) // 主代理
                .name(AgentDefinition.AGENT_MAIN) // 名字
                .toolsAdd(options.getTools()) // 工具权限
                .systemPrompt(options.getSystemPrompt())// 系统提示词
                .build();

        ReActAgent.Builder agentBuilder = getAgentBuilder(agentDefinition, null);

        return agentBuilder.build();
    }


    /**
     * 获取会话（不存在则新建）
     *
     * <p>只想取已存在的会话、不想顺带新建时，用 {@link #getSessionOrNull(String)}。</p>
     */
    public AgentSession getSession(String sessionId) {
        return options.getSessionProvider().getSession(sessionId, null, true);
    }

    public AgentSession getSession(String sessionId, boolean createIfAbsent) {
        return options.getSessionProvider().getSession(sessionId, null, createIfAbsent);
    }

    /**
     * 获取子会话（如子代理任务会话）：带父会话标识，提供者可据此把它存在父会话之下，
     * 删除父会话时一并删除。语义见 {@link AgentSessionProvider#getSession(String, String, boolean)}。
     *
     * @param parentSessionId 父会话标识（null = 顶层会话，等同 {@link #getSession(String, boolean)}）
     * @since 4.2.0
     */
    @Nullable
    public AgentSession getSession(String sessionId, @Nullable String parentSessionId, boolean createIfAbsent) {
        return options.getSessionProvider().getSession(sessionId, parentSessionId, createIfAbsent);
    }

    /**
     * 获取已存在的会话（不存在返回 null，且不新建）
     *
     * <p>给定时任务、只读查询等「会话必须已存在」的场景用：用 {@link #getSession(String)}
     * 会把已删除的会话重新建出来。是否「存在」由会话提供者判定。</p>
     *
     * @since 4.2.0
     */
    @Nullable
    public AgentSession getSessionOrNull(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return null;
        }
        return options.getSessionProvider().getSession(sessionId, null, false);
    }

    /**
     * 永久删除会话的引擎侧善后：通知全部扩展 {@link HarnessExtension#onSessionRemove}
     * （如撤掉该会话的定时任务）。
     *
     * <p><b>只做通知</b>：不取会话实例、不删存储、不判忙——这三件归宿主。
     * 宿主删除顺序固定为：判忙（忙则拒绝）→ 本方法 → 移出内存 → 删除存储。
     * 本方法必须在删除存储之前调用，否则定时任务可能在中间时段触发，把会话重新建出来。</p>
     *
     * <p>只是把会话移出内存（下次还会重建）时<b>不要</b>调用本方法。</p>
     *
     * @param sessionId 会话标识（null 或空串直接返回）
     * @since 4.2.0
     */
    public void removeSession(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        programInbox.remove(sessionId);
        sessionControl.removeSession(sessionId);
        if (memory != null) {
            memory.cancel(sessionId);
        }
    }




    public ChatModel getMainModel() {
        return getMainAgent().getModel();
    }

    public ReActAgent getMainAgent() {
        ReActAgent agent = this.mainAgent; // 引入局部变量，仅执行一次 volatile read
        if (agent == null) {
            agentLock.lock();
            try {
                if (this.mainAgent == null) {
                    this.mainAgent = createMainAgent();
                }
                agent = this.mainAgent;
            } finally {
                agentLock.unlock();
            }
        }

        return agent;
    }

    /**
     * 刷新主代理
     */
    public void refreshMainAgent() {
        agentLock.lock();
        try {
            this.mainAgent = null;
        } finally {
            agentLock.unlock();
        }
    }

    /**
     * 弃用但不能删掉（向下兼容需要）
     *
     * @deprecated 4.2.0 {@link #getAgentOrMain(AgentSession, String)}（没有会话传 null）；
     * 只要名字时用 {@link #resolveAgent(AgentSession, String)}，不必构建代理
     */
    @Deprecated
    public ReActAgent getAgentOrMain(String agentName) {
        return getAgentOrMain(null, agentName);
    }

    /**
     * 按名字取子代理；不存在或不可用时回落主代理。
     *
     * <p>取代理不带语言：语言属于一轮。内置子代理的提示词在推理时按本轮语言取，
     * 本轮语言是请求上的 {@code options.locale}，不给时为引擎语言（{@link Builder#locale(Locale)}）。</p>
     *
     * @since 4.2.0
     */
    public ReActAgent getAgentOrMain(@Nullable AgentSession session, String agentName) {
        AgentDefinition definition = resolveAgent(session, agentName);
        if (definition == null) {
            return getMainAgent();
        }
        return getAgentBuilder(definition, null).build();
    }

    public ReActAgent.Builder getAgentBuilder(AgentDefinition definition) {
        return getAgentBuilder(definition, null);
    }

    public ReActAgent.Builder getAgentBuilder(AgentDefinition definition, @Nullable String sessionModel) {
        return AgentFactory.create(this, definition, sessionModel);
    }

    /**
     * 子代理构建器
     *
     * <p>与 {@link #getAgentOrMain(AgentSession, String)} 一样不带语言：语言给在请求上。</p>
     *
     * @return 不存在时为 null
     * @since 4.2.0
     */
    public ReActAgent.Builder getAgentBuilderOrNull(@Nullable AgentSession session, String agentName, String sessionModel) {
        AgentDefinition definition = resolveAgent(session, agentName);
        if (definition == null) {
            return null;
        }

        return getAgentBuilder(definition, sessionModel);
    }

    /**
     * 子代理在指定语言下的描述（给人看的清单、补全、设置页用）。
     *
     * <p>只有内置子代理有语言版本（见 {@link BuiltinAgentI18n}），其它定义为自己的描述。
     * 系统提示词不必取：它在推理时按本轮语言自动切换。</p>
     *
     * @param definition 定义（null 返回 null）
     * @param locale     语言（null 为默认语言）
     * @since 4.2.0
     */
    public @Nullable String getAgentDescription(@Nullable AgentDefinition definition, @Nullable Locale locale) {
        return BuiltinAgentI18n.descriptionOf(definition, locale);
    }

    /**
     * 按名字解析子代理定义（引擎级，含挂载目录），只返回可用的定义（见 {@link AgentManager#isAvailable}）。
     *
     * <p>{@code session} 当前不参与解析，保留它是为了宿主按会话调用时不必改签名。</p>
     *
     * @return 不存在或不可用时为 null
     * @since 4.2.0
     */
    @Nullable
    public AgentDefinition resolveAgent(@Nullable AgentSession session, @Nullable String agentName) {
        if (Assert.isEmpty(agentName)) {
            return null;
        }
        return agentManager.getAgentOrNull(agentName);
    }

    /**
     * 弃用但不能删掉（向下兼容需要）
     *
     * @deprecated 4.2.0 {@link #handle(HarnessInput)}
     */
    @Deprecated
    public ReActRequest prompt(Prompt prompt) {
        return promptDo(prompt, null);
    }

    /**
     * 弃用但不能删掉（向下兼容需要）
     *
     * @deprecated 4.2.0 {@link #handle(HarnessInput)}
     */
    @Deprecated
    public ReActRequest prompt(Prompt prompt, ReActAgent targetAgent) {
        return promptDo(prompt, targetAgent);
    }


    /**
     * 弃用但不能删掉（向下兼容需要）
     *
     * @deprecated 4.2.0 {@link #handle(HarnessInput)}
     */
    @Deprecated
    public ReActRequest prompt(String prompt) {
        return promptDo(Prompt.of(prompt), null);
    }


    /**
     * 弃用但不能删掉（向下兼容需要）
     *
     * @deprecated 4.2.0 {@link #handle(HarnessInput)}
     */
    @Deprecated
    public ReActRequest prompt(String prompt, ReActAgent targetAgent) {
        return promptDo(Prompt.of(prompt), targetAgent);
    }


    /**
     * 恢复执行（最近一个工作记忆）
     *
     * <p>弃用但不能删掉（向下兼容需要）</p>
     *
     * @since 4.2.0
     * @deprecated 4.2.0 {@link #handle(HarnessInput)}
     */
    @Deprecated
    public ReActRequest resume() {
        return promptDo(null, null);
    }

    /**
     * 恢复执行（最近一个工作记忆）
     *
     * <p>弃用但不能删掉（向下兼容需要）</p>
     *
     * @since 4.2.0
     * @deprecated 4.2.0 {@link #handle(HarnessInput)}
     */
    @Deprecated
    public ReActRequest resume(ReActAgent targetAgent) {
        return promptDo(null, targetAgent);
    }


    protected ReActRequest promptDo(Prompt prompt, ReActAgent targetAgent) {
        if (targetAgent == null) {
            targetAgent = getMainAgent();
        }

        final String agentName = targetAgent.name();

        // 与 targetAgent.prompt(prompt) 等价（ReActAgent 内部即 new ReActRequest(agent, prompt)），
        // 换成能携带受理占位的子类：handle 受理的 TASK 由请求自己在开流时释放占位。
        return new AdmittedRequest(targetAgent, prompt, activeRuns, admissions, taskTalent, programInbox)
                .options(o -> {
                    o.retryConfig(options.getModelRetries());
                    o.maxTurns(options.getMaxTurns());
                    o.sessionWindowSize(options.getSessionWindowSize());
                    o.historyPolicy(options.getHistoryPolicy());

                    for (HarnessExtension extension : getExtensions()) {
                        if (extension.isEnabled()) {
                            extension.onRequestAssemble(this, agentName, false, o);
                        }
                    }
                });
    }



    /**
     * 处理一次输入（文本版）
     *
     * @see #handle(HarnessInput)
     */
    public InputOutcome handle(AgentSession session, String text) {
        return handle(HarnessInput.of(session, text));
    }


    /**
     * 处理一次完整输入（唯一执行入口）
     * <p>
     * 第 0 步是受理判定（与占位、入积压同一把会话锁）：会话忙时可排队的输入进积压
     * （{@link InputOutcome.Kind#DEFERRED}），不可排队或有待审批卡时拒绝（{@link InputOutcome.Kind#REJECTED}）；
     * 程序派发的一轮、忙时可执行的命令（{@code runnableWhenBusy}）与审批决策按输入本身放行。
     * 受理之后一次调用完成五件事：命令识别与执行、HITL 决策应用、附件装配 + 子代理解析、
     * Prompt 构建、请求装配。宿主只需关心「回执怎么渲染」与「流怎么消费」。
     *
     * <p><b>占位由引擎管</b>：返回 TASK 时会话保持占用，直到请求开流（{@code stream()} 订阅，运行流已登记）
     * 或 {@code call()} 结束——宿主把订阅调度到别的线程也不会出现两条流并发。宿主拿到 TASK 决定不执行时调
     * {@link InputOutcome#discard()}；其余结局在返回前已释放。</p>
     *
     * <p>HITL 决策与续流可合并为一次调用：{@code .hitl(action, callId).resume(true)} 会在写入决策后
     * 尝试续流。是否真的续流由引擎自检后决定，宿主只 switch {@link InputOutcome.Kind}：</p>
     * <ul>
     * <li>{@link InputOutcome.Kind#TASK} —— 已续流（决策写入，且本批已齐备）；</li>
     * <li>{@link InputOutcome.Kind#HITL} —— 未续流。再用 {@link InputOutcome#isHitlApplied()} 与
     * {@link InputOutcome#getPendingHitlCount()} 区分：决策未命中（过期卡）/ 本批尚有未决卡 / 宿主未传 resume。</li>
     * </ul>
     * <p>不传 {@code resume} 则只写决策，无论本批是否齐备都返回 {@link InputOutcome.Kind#HITL}。
     * 决策动作是 {@link org.noear.solon.ai.agent.react.intercept.HITLAction} 枚举，
     * 线上字符串的解析由宿主完成（{@code HITLAction.of(action)}）。</p>
     *
     * <pre>{@code
     * InputOutcome outcome = engine.handle(HarnessInput.of(session, input)
     *         .selectedModel(model).selectedAgent(agent));
     *
     * switch (outcome.getKind()) {
     *     case TASK:   // 有可执行的任务（命令触发的也在这里，回执由 isCommand() 读回）
     *         if (outcome.hasReply()) {
     *             render(outcome.getCommandOutput());
     *         }
     *         outcome.getRequest().stream().subscribe(event -> render(event));
     *         break;
     *     case REPLY:  // 只有回执（含命令在本渠道不可用）
     *         render(outcome.getCommandOutput());
     *         break;
     *     case DEFERRED: // 会话忙，已进积压：回执排队位置，并触发宿主自己的续发
     *         ackQueued(outcome.getBacklogPosition());
     *         break;
     *     case REJECTED: // 未受理（待审批 / 忙且无处可延 / 附件不能排队）
     *         renderError(outcome.getRejectReason().code(), outcome.getRejectDetail());
     *         break;
     *     case HITL:   // 决策已写入但未续流（未传 resume），是否恢复流由宿主决定
     *     default:     // IGNORED：无事可做
     *         break;
     * }
     * }</pre>
     *
     * <p>宿主取流只有一条路径：{@code outcome.getRequest().stream()}。回执读
     * {@code outcome.getCommandOutput()}，两者的先后顺序与订阅时机均由宿主掌握
     * （各端时序要求不同：CLI 即时写终端、Web 要求流门复位早于回执、桌面需要序号回放）。</p>
     *
     * <p><b>会就地修改传入的输入</b>：新消息上按目标智能体的声明（{@code skills} / {@code mcpServers}）
     * 把选择补到 {@code input} 上（只有输入未显式选择时），所以返回后 {@code input.getSelectedSkills()}
     * 可能就是本轮生效值。同一个实例不应重试重提——重提时那些值会被当成显式选择；经宿主骨架
     * （{@code HarnessHost}）提交时改的是 {@code copyFor} 的副本，调用方手里的对象不变。</p>
     *
     * @param input 输入上下文（含命令上下文工厂，为空时使用缓冲式默认实现）
     */
    public InputOutcome handle(HarnessInput input) {
        InputOutcome outcome = inputPipeline.handle(input);
        if (outcome.getKind() == InputOutcome.Kind.TASK && !input.isProgram() && !input.isResume()
                && !input.isHitlDecision() && !outcome.isCommand() && !outcome.isBesideRunning()
                && outcome.getRequest() instanceof AdmittedRequest
                && ((AdmittedRequest) outcome.getRequest()).hasAdmission()) {
            // 占位尚未交给调用方：命令内部重入没有独立占位，积压中的真实用户消息则会在续发时受理。
            taskTalent.onUserAdmitted(input.getSession());
        }
        return outcome;
    }

    /** 投递一轮程序输入；同一会话的待派发条目按 FIFO 处理。 */
    @Preview("4.3")
    public CompletableFuture<RoundResult> submitProgram(AgentSession session, ProgramRound round) {
        return programInbox.offer(session, round);
    }

    /** 按注册顺序选择首个认领 sessionId 的宿主。channel 是宿主标识，不是输入来源过滤器。 */
    @Preview("4.3")
    public void addProgramDispatcher(String channel, @Nullable Predicate<String> claim, ProgramDispatcher dispatcher) {
        programInbox.addDispatcher(channel, claim, dispatcher);
    }

    /** 宿主在调用 handle 前拒绝输入；无票据或票据不再等待受理时不处理。 */
    @Internal
    public void rejectProgramBeforeHandle(HarnessInput input, RejectReason reason) {
        programInbox.finishBeforeHandle(input, ProgramInbox.result(RoundResult.Reason.DROPPED, "rejected:" + reason.code()));
    }

    /** 宿主在调用 handle 前遇到异常；不重派这次输入。 */
    @Internal
    public void failProgramBeforeHandle(HarnessInput input, Throwable error) {
        programInbox.finishBeforeHandle(input, ProgramInbox.failed("not_started", error));
    }

    ProgramInbox programInbox() {
        return programInbox;
    }

    /** 清空对话的命令在清除历史前撤回尚未运行的程序轮。 */
    @Internal
    public void clearPendingPrograms(AgentSession session) {
        programInbox.cancelPending(session, "cleared", false);
    }



    /**
     * 中断会话当前的运行（唯一的一步式停流入口；三种方式见 {@link InterruptMode}）。
     *
     * <ul>
     *   <li>{@link InterruptMode#INTERRUPT_ALL}：用户停止。回调扩展的中断参与（如积压插件清待执行项）、
     *       释放运行流句柄、补写取消消息（带 runId 元数据）与快照。{@code /interrupt} 命令也走这里，
     *       不存在第二套中断逻辑；等价于 {@link #prepareInterrupt} + {@link InterruptPlan#commit()}。</li>
     *   <li>{@link InterruptMode#CANCEL_STREAM}：程序取消。只停流并推进取消代数，不清积压、不写历史。</li>
     *   <li>{@link InterruptMode#PREEMPT_STREAM}：为新一轮腾位。只停流，不推进取消代数。</li>
     * </ul>
     *
     * <p><b>先清积压再停流</b>（INTERRUPT_ALL）：{@link HarnessExtension#onSessionInterrupt} 保证在认领/停流之前回调。
     * 停流后宿主常在终态回调里续发队首，顺序颠倒会把刚被停掉的任务重新推起来。</p>
     *
     * <p>三种方式都先做归属检查：非持有节点什么都不做（不清积压、不推进代数），返回 {@code NOT_OWNER}，
     * 宿主按 {@link HarnessResult#getOwner()} 转发。</p>
     *
     * <p>值为 false 不代表什么都没发生：INTERRUPT_ALL / CANCEL_STREAM 的取消代数依然推进，
     * 「已创建、尚未订阅」的流也会被随后拦住。</p>
     *
     * <pre>{@code
     * if (Boolean.TRUE.equals(engine.interrupt(session, InterruptMode.INTERRUPT_ALL).getValue())) {
     *     engine.handle(HarnessInput.of(session, "改用 PostgreSQL 方言重写迁移脚本"));
     * }
     * }</pre>
     *
     * @param mode 中断方式（不能为 null）
     * @return OK（值为「确有运行中的流被停掉」；会话为 null 时为 false）或 NOT_OWNER
     * @since 4.2.0
     */
    public HarnessResult<Boolean> interrupt(@Nullable AgentSession session, InterruptMode mode) {
        return sessionControl.interrupt(session, mode);
    }

    /**
     * 两段式中断的第一段：扩展中断参与（清积压等）+ 原子认领运行句柄（不停流、不写取消消息）。
     *
     * <p>给需要自定义终态时序的宿主（如 Web 的「先落库 → error → done → 最后停流」）留出
     * 编排窗口；编排完调用 {@link InterruptPlan#commit()} 提交。不需要自定义时序的宿主
     * 用 {@code interrupt(session, InterruptMode.INTERRUPT_ALL)} 即可（等价于 prepare + commit）。</p>
     *
     * <p>非持有节点返回 {@link InterruptPlan#isNotOwner()} 为 true 的空计划。</p>
     *
     * <p>计划必须闭合：用 try-with-resources 持有，或确保任何路径上都调
     * {@link InterruptPlan#close()}（与 commit 等价且幂等）——忘记闭合会留下一条
     * 无法再次取消的孤儿流。</p>
     *
     * <pre>{@code
     * try (InterruptPlan plan = engine.prepareInterrupt(session)) {
     *     if (plan == null || !plan.hasActiveRun()) { emitFallbackDone(); return; }
     *     emitError(cancelText);
     *     emitDone();
     *     plan.commit();
     * }
     * }</pre>
     *
     * @return 中断计划；null 仅当会话为 null。无活跃流时返回 {@code hasActiveRun()==false}
     *         的计划（积压与取消代数已处理，宿主走空态出口）
     * @since 4.2.0
     */
    @Nullable
    public InterruptPlan prepareInterrupt(@Nullable AgentSession session) {
        return sessionControl.prepareInterrupt(session);
    }


    /**
     * 读取会话运行态快照（核心事实 + 各扩展贡献的事实，一次读全）
     *
     * <p>宿主的「能不能接新输入」判定需要同时看运行流、挂起卡、积压等多项。读一次快照即可，不要自己拼。
     * 核心事实由 {@link SessionStatus#builder} 读定，扩展事实由 {@link HarnessExtension#contributeSessionStatus} 贡献
     * （按插件自定义的 {@link SessionStatus.Key} 读取，如 {@code QueueExtension.STATUS_PENDING}）。</p>
     *
     * <p>只想问「现在能不能注入一轮程序任务」用 {@link #isIdle(AgentSession)}，不要自己拼。</p>
     *
     * @since 4.2.0
     */
    public SessionStatus status(@Nullable AgentSession session) {
        return sessionControl.status(session);
    }

    /**
     * 会话是否完全空闲（可以注入一轮程序任务）。
     *
     * <p>口径：不占用（无运行流、不在受理窗口、无待审批卡，即 {@link SessionStatus#isOccupied()} 为假）
     * <b>且</b>没有任何积压能力报告待执行输入（{@link InputBacklog#hasPending}）——有积压时注入等于插队。
     * 两项在同一把会话锁内读取，结果一致。</p>
     *
     * <p>给 goal 调度、宿主定时任务等「程序代替用户发起一轮」的场景做预判用；
     * 真正的受理仍在 {@link #handle(HarnessInput)} 第 0 步（忙时程序轮次得到 {@code REJECTED("busy")}）。</p>
     *
     * @return session 为 null 时返回 false（无从注入）
     * @since 4.2.0
     */
    public boolean isIdle(@Nullable AgentSession session) {
        return sessionControl.isIdle(session);
    }


    /**
     * 输入是否为「忙碌可穿透」的斜杠命令（与 {@link #handle} 第 0 步的受理判定是同一份实现）。
     *
     * <p>宿主的受理控制需要回答「这条输入能不能在任务运行中被受理」。答案不该由宿主
     * 复刻「解析命令名 → 查注册表 → 读 terminalOnly/runnableWhenBusy」这条链——
     * 三处口径任一漂移（前缀、大小写、参数切分），忙态旁路就会静默失效。
     * 本方法把该判定收归引擎，宿主只需一个布尔。</p>
     *
     * <p>判定口径：输入识别命令（{@link HarnessInput#isCommandAware()}）、不带附件、不是审批决策或续流；
     * 文本以引擎命令前缀开头、能解析出已注册且启用的命令、该命令声明 {@link Command#runnableWhenBusy()}；
     * {@link Command#terminalOnly()} 的命令仅在 {@link HarnessInput#isTerminal()} 时算。
     * Web / IM 宿主传 {@code HarnessInput.of(session, text)}（非终端）即可。</p>
     *
     * <p><b>注意</b>：本方法只回答「忙态是否放行」，不回答「空闲时能否启动任务」。
     * 后者（如 {@code /steer}）仍由宿主按自己的占位闩语义处理。</p>
     *
     * @see Command#runnableWhenBusy()
     * @since 4.2.0
     */
    public boolean isRunnableWhenBusy(@Nullable HarnessInput input) {
        return sessionControl.isRunnableWhenBusy(input);
    }

    /**
     * 解析输入对应的已注册命令（未以命令前缀开头、只有前缀、或未注册时返回 null）。
     *
     * <p>宿主在忙态/空闲态之间分流前常需先知道「这是不是一条命令」，
     * 但不应自行解析前缀与参数。命名/前缀口径的唯一实现留在引擎侧。</p>
     *
     * @since 4.2.0
     */
    @Nullable
    public Command resolveCommand(@Nullable String input) {
        return sessionControl.resolveCommand(input);
    }

    public static Builder of(String workspace, String harnessHome) {
        return new Builder(workspace, harnessHome);
    }

    public static class Builder {
        private long programDispatchTimeoutMs = 30_000L;
        private long programSweepIntervalMs = 2_000L;
        private int programMaxQueuedPerSession = 32;
        private int programHeadlessMaxThreads = 64;
        private boolean taskCrossRound = true;
        private TaskCompletionDelivery taskCompletionDelivery = TaskCompletionDelivery.WAKEUP;
        private int taskMaxConsecutiveWakes;

        /** 后台任务能否活过父代理本轮，默认开启。 */
        public Builder taskCrossRound(boolean value) {
            taskCrossRound = value;
            return this;
        }

        /** 完成后尝试开程序轮，或仅留给下一次推理。 */
        public Builder taskCompletionDelivery(TaskCompletionDelivery value) {
            if (value == null) {
                throw new IllegalArgumentException("taskCompletionDelivery is required");
            }
            taskCompletionDelivery = value;
            return this;
        }

        /** 连续任务通知轮上限，0 表示不限。 */
        public Builder taskMaxConsecutiveWakes(int value) {
            if (value < 0) {
                throw new IllegalArgumentException("taskMaxConsecutiveWakes must be >= 0");
            }
            taskMaxConsecutiveWakes = value;
            return this;
        }

        public Builder programDispatchTimeoutMs(long value) {
            if (value <= 0) {
                throw new IllegalArgumentException("programDispatchTimeoutMs must be > 0");
            }
            programDispatchTimeoutMs = value;
            return this;
        }

        public Builder programSweepIntervalMs(long value) {
            if (value < 0) {
                throw new IllegalArgumentException("programSweepIntervalMs must be >= 0");
            }
            programSweepIntervalMs = value;
            return this;
        }

        public Builder programMaxQueuedPerSession(int value) {
            if (value <= 0) {
                throw new IllegalArgumentException("programMaxQueuedPerSession must be > 0");
            }
            programMaxQueuedPerSession = value;
            return this;
        }

        /** 程序派发与无头执行共用的工作线程上限。 */
        public Builder programHeadlessMaxThreads(int value) {
            if (value <= 0) {
                throw new IllegalArgumentException("programHeadlessMaxThreads must be > 0");
            }
            programHeadlessMaxThreads = value;
            return this;
        }
        private final HarnessOptions options;
        /** 部署模式预设在 build() 时合成；显式设过的字段不被预设覆盖 */
        private DeployMode deployMode;
        private final Set<String> explicit = new HashSet<>();

        private Builder explicit(String field, Object value) {
            if (value != null) {
                explicit.add(field);
            }
            return this;
        }

        public Builder(String workspace, String harnessHome) {
            this.options = new HarnessOptions(workspace, harnessHome);
        }

        // ========== 服务注入（代理到 options） ==========

        public Builder sessionProvider(AgentSessionProvider sessionProvider) {
            options.setSessionProvider(sessionProvider);
            return this;
        }

        /**
         * 人工介入拦截器
         */
        public Builder hitlInterceptor(HITLInterceptor hitlInterceptor) {
            options.setHitlInterceptor(hitlInterceptor);
            return this;
        }

        /**
         * 本工作区（项目）记忆来源（挂载为 {@code @workspace-memory}；本地目录用 {@code FileMountSource}，也可以是 db 等实现）
         *
         * @since 4.3.0
         */
        public Builder memoryWorkspaceSource(MountSource source) {
            options.setMemoryWorkspaceSource(source);
            return this;
        }

        /**
         * 跨项目的用户记忆来源（挂载为 {@code @user-memory}）
         *
         * @since 4.3.0
         */
        public Builder memoryUserSource(MountSource source) {
            options.setMemoryUserSource(source);
            return this;
        }

        /**
         * 某个作用域的 {@code MEMORY.md} 索引加载上限（超出截断并附提示；缺省工作区 200 行 / 25000 字符，用户 100 行 / 12000 字符）
         *
         * @since 4.3.0
         */
        public Builder memoryIndexLimit(MemoryScope scope, int maxLines, int maxChars) {
            options.setMemoryIndexLimit(scope, maxLines, maxChars);
            return this;
        }

        // ========== 简单属性配置（代理到 options） ==========

        public Builder systemPrompt(String systemPrompt) {
            options.setSystemPrompt(systemPrompt);
            return this;
        }

        public Builder userAgent(String userAgent) {
            options.setUserAgent(userAgent);
            return this;
        }

        /**
         * 引擎级代理（host/port 形式），构建期配置。
         *
         * @since 4.0.5
         */
        public Builder httpProxy(String host, int port) {
            options.setHttpProxy(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(host, port)));
            return this;
        }

        /**
         * 引擎级代理（java.net.Proxy 形式），构建期配置；传 null 表示直连。
         *
         * @since 4.0.5
         */
        public Builder httpProxy(Proxy proxy) {
            options.setHttpProxy(proxy);
            return this;
        }

        /**
         * 引擎级 http 定制钩子（每次 LLM 请求创建 HttpUtils 后执行，可覆盖/追加 proxy、header、timeout 等）。
         *
         * @since 4.0.5
         */
        public Builder httpCustomizeAdd(Consumer<HttpUtils> httpCustomize) {
            options.addHttpCustomize(httpCustomize);
            return this;
        }

        public Builder httpCustomizeSet(Consumer<HttpUtils> httpCustomize) {
            options.setHttpCustomize(httpCustomize);
            return this;
        }

        /**
         * 最大推理回合数（0 表示不限，缺省 0；到上限时停用工具，让模型用文字收尾）
         */
        public Builder maxTurns(Integer maxTurns) {
            options.setMaxTurns(maxTurns);
            return this;
        }

        /**
         * 受理占位时限（毫秒，缺省 60000）。
         *
         * <p>{@code handle} 返回 TASK 时会话被占位，直到请求开流（{@code stream()} 被订阅）或
         * {@code call()} 结束。宿主拿到 TASK 却始终不开流（且没有 {@code discard()}）时，超过时限的占位不再算占用，
         * 会话不会被永久卡住。</p>
         *
         * @since 4.2.0
         */
        public Builder admissionTimeoutMs(Long admissionTimeoutMs) {
            options.setAdmissionTimeoutMs(admissionTimeoutMs);
            return this;
        }

        /**
         * @deprecated 4.3.0 此方法已无用
         */
        @Deprecated
        public Builder autoRethink(Boolean autoRethink) {
            return this;
        }

        public Builder sessionWindowSize(Integer sessionWindowSize) {
            options.setSessionWindowSize(sessionWindowSize);
            return this;
        }

        /**
         * 引擎缺省的会话历史策略（缺省 simple；见 {@link HistoryPolicies}）
         *
         * @since 4.2.0
         */
        public Builder historyPolicy(HistoryPolicy historyPolicy) {
            options.setHistoryPolicy(historyPolicy);
            return this;
        }

        /**
         * 压缩触发的上下文占比（(0, 1]，缺省 0.75；只按 Token 估算触发，不按消息条数）
         */
        public Builder compressionThreshold(Double maxContextRatio) {
            options.setCompressionMaxContextRatio(maxContextRatio);
            return this;
        }

        public Builder compressionDefaultContextLength(Long defaultContextLength) {
            options.setCompressionDefaultContextLength(defaultContextLength);
            return this;
        }

        public Builder compressionInterceptor(ContextCompressionInterceptor compressionInterceptor) {
            options.setCompressionInterceptor(compressionInterceptor);
            return this;
        }

        public Builder stopLoopInterceptor(StopLoopInterceptor stopLoopInterceptor) {
            options.setStopLoopInterceptor(stopLoopInterceptor);
            return this;
        }

        public Builder cacheControl(CacheControl cacheControl) {
            options.setCacheControl(cacheControl);
            return this;
        }

        public Builder memoryEnabled(Boolean memoryEnabled) {
            options.setMemoryEnabled(memoryEnabled);
            return this;
        }

        /**
         * 每轮结束后的后台记忆提取（缺省关：每轮多一次模型调用）
         *
         * @since 4.3.0
         */
        public Builder memoryExtractEnabled(boolean memoryExtractEnabled) {
            options.setMemoryExtractEnabled(memoryExtractEnabled);
            return this;
        }

        /**
         * 后台记忆提取用的模型（为空时用缺省模型）
         *
         * @since 4.3.0
         */
        public Builder memoryExtractModel(String memoryExtractModel) {
            options.setMemoryExtractModel(memoryExtractModel);
            return this;
        }

        /**
         * 后台记忆提取的回合上限（缺省 5）
         *
         * @since 4.3.0
         */
        public Builder memoryExtractMaxTurns(int memoryExtractMaxTurns) {
            options.setMemoryExtractMaxTurns(memoryExtractMaxTurns);
            return this;
        }

        public Builder sandboxEnabled(Boolean sandboxEnabled) {
            options.setSandboxEnabled(sandboxEnabled);
            return explicit("sandboxEnabled", sandboxEnabled);
        }

        public Builder sandboxAllowUserHome(Boolean sandboxAllowUserHome) {
            options.setSandboxAllowUserHome(sandboxAllowUserHome);
            return explicit("sandboxAllowUserHome", sandboxAllowUserHome);
        }

        public Builder sandboxSystemRestrict(Boolean sandboxSystemRestrict) {
            options.setSandboxSystemRestrict(sandboxSystemRestrict);
            return explicit("sandboxSystemRestrict", sandboxSystemRestrict);
        }

        /**
         * 目录/名称排除规则（统一来源）：终端工具、代码清单、技能采样都从这里取。
         *
         * <p>宿主（如 soloncode）从 settings.json 构造后传入；缺省为官方默认表。</p>
         */
        public Builder ignoreRules(IgnoreRules ignoreRules) {
            options.setIgnoreRules(ignoreRules);
            return this;
        }

        // ========== 权限系统 ==========

        /**
         * 添加权限规则
         */
        public Builder permissionRuleAdd(PermissionRule rule) {
            options.updatePermissionContext(ctx -> ctx.addRule(rule));
            return this;
        }

        public Builder hitlEnabled(Boolean hitlEnabled) {
            options.setHitlEnabled(hitlEnabled);
            return this;
        }

        public Builder subagentEnabled(Boolean subagentEnabled) {
            options.setSubagentEnabled(subagentEnabled);
            return this;
        }

        /**
         * 技能自动发现（缺省 true；传 null 不变）。
         *
         * <p>关闭后，本轮没有技能选择（输入 / 会话级选择、智能体声明的 {@code skills}、子代理继承的选择）时
         * 不提供任何技能，技能清单与技能工具都不出现；有选择时行为不变。对共用本引擎的所有入口生效，
         * 没有技能选择入口的宿主只能用到智能体声明的技能。</p>
         *
         * @since 4.3.0
         */
        public Builder skillDiscoveryEnabled(Boolean skillDiscoveryEnabled) {
            options.setSkillDiscoveryEnabled(skillDiscoveryEnabled);
            return this;
        }

        /**
         * 是否注入项目规范（AGENTS.md，缺省 true）
         *
         * <p>开启时，主代理与所有子代理都会带上 AGENTS.md（代理定义里没有单独的开关；文件名写死，不读 CLAUDE.md），
         * 规则见 {@link ProjectRulesTalent}：经工作区来源读取本轮工作目录由近及远到工作区根每一层的 AGENTS.md；
         * 每次运行现读进系统提示词，运行中途的变更以消息追加；read / ls 读到子目录时按需加载该处的规范。</p>
         *
         * <p>只处理项目各层这一通用约定。用户级规范（如 {@code ~/.xxx/AGENTS.md}）、工具专属目录里的规范等位置因产品而异，
         * 框架不读，由宿主自行读取（例如并入 {@link #systemPrompt}）。</p>
         *
         * <p>这里的「规范」指 AGENTS.md 项目说明（Project rules），
         * 与权限规则（{@link #permissionRuleAdd(PermissionRule)}）无关，关闭它不影响权限判定。</p>
         *
         * @since 4.2.0
         */
        public Builder projectRulesEnabled(Boolean projectRulesEnabled) {
            options.setProjectRulesEnabled(projectRulesEnabled);
            return this;
        }

        /**
         * 子代理任务默认并发上限（默认 5，取值 1~{@link TaskTalent#MAX_CONCURRENCY}；
         * 0 = 未设置即取默认，超出上界按上界处理，<b>不存在「不限制」</b>）
         *
         * <p>仅在模型未配置 {@code AiConfig#concurrency} 时生效；模型配了就以模型为准。</p>
         */
        public Builder subagentDefaultConcurrency(Integer subagentDefaultConcurrency) {
            options.setSubagentDefaultConcurrency(subagentDefaultConcurrency);
            return this;
        }

        public Builder bashAsyncEnabled(Boolean bashAsyncEnabled) {
            options.setBashAsyncEnabled(bashAsyncEnabled);
            return explicit("bashAsyncEnabled", bashAsyncEnabled);
        }

        public Builder apiRetries(Integer apiRetries) {
            options.setApiRetries(apiRetries);
            return this;
        }

        public Builder mcpRetries(Integer mcpRetries) {
            options.setMcpRetries(mcpRetries);
            return this;
        }

        public Builder modelRetries(Integer modelRetries) {
            options.setModelRetries(modelRetries);
            return this;
        }

        // ========== 集合类配置（代理到 options） ==========

        public Builder toolsAdd(ToolName... tools) {
            options.addTools(tools);
            return this;
        }

        public Builder toolsAdd(Collection<String> tools) {
            options.getTools().addAll(tools);
            return this;
        }

        public Builder disallowedToolsAdd(ToolName... tools) {
            options.addDisallowedTools(tools);
            return this;
        }

        public Builder disallowedToolsAdd(Collection<String> tools) {
            options.getDisallowedTools().addAll(tools);
            return this;
        }

        /**
         * 禁用子代理（按名字，内置与自定义同口径）：禁用后列表不再列出、按名字也解析不到。
         * 运行期用 {@code engine.getAgentManager().disallowAgent(...)} / {@code allowAgent(...)}（SERVER 模式封口后不可改）。
         *
         * @since 4.2.0
         */
        public Builder disallowedAgentsAdd(String... agentNames) {
            options.getDisallowedAgents().addAll(Arrays.asList(agentNames));
            return this;
        }

        /**
         * 禁用子代理（同 {@link #disallowedAgentsAdd(String...)}）
         *
         * @since 4.2.0
         */
        public Builder disallowedAgentsAdd(Collection<String> agentNames) {
            options.getDisallowedAgents().addAll(agentNames);
            return this;
        }

        /** 挂载扩展（构建期；同一实例重复添加只算一次，null 忽略） */
        public Builder extensionAdd(HarnessExtension val) {
            if (val != null && containsSame(options.getExtensions(), val) == false) {
                options.getExtensions().add(val);
            }
            return this;
        }

        public Builder modelAdd(ChatConfig val) {
            options.addModel(val);
            return this;
        }

        public Builder modelAdd(Iterable<ChatConfig> models) {
            for (ChatConfig val : models) {
                options.addModel(val);
            }
            return this;
        }

        /**
         * harness 状态数据来源（默认 {@code <workspace>/<harnessHome>} 本地目录）。
         *
         * <p>可替换为 db / http 等任意 {@link MountSource}，实现算存分离；它不注册进挂载表，模型不可见。</p>
         *
         * @since 4.2.0
         */
        public Builder stateSource(MountSource stateSource) {
            options.setStateSource(stateSource);
            return this;
        }

        public Builder mountAdd(Mount mount) {
            if (mount != null && BUILTIN_AGENT_MOUNT.equals(normalizeMountAlias(mount.getAlias()))) {
                throw new IllegalArgumentException("Built-in mount cannot be replaced: " + BUILTIN_AGENT_MOUNT);
            }
            options.mountManager.register(mount);
            return this;
        }

        public Builder commandAdd(Command command) {
            options.commandRegistry.register(command);
            return this;
        }

        public Builder commandLoad(MountSource source, String dir) {
            options.commandRegistry.load(source, dir);
            return this;
        }

        public Builder mcpServerAdd(String name, McpServerParameters params) {
            options.getMcpServers().put(name, params);
            return this;
        }

        /**
         * 添加 OpenAPI 源（以 {@code source.getDocUrl()} 为键，与运行期 {@link #addApiServer(ApiSource)} 一致）
         */
        public Builder apiServerAdd(ApiSource source) {
            options.getApiServers().put(source.getDocUrl(), source);
            return this;
        }

        /**
         * @deprecated 4.3.0 键按 docUrl 统一（否则 {@code removeApiServer(docUrl)} 删不掉），用 {@link #apiServerAdd(ApiSource)}
         */
        @Deprecated
        public Builder apiServerAdd(String name, ApiSource source) {
            return apiServerAdd(source);
        }

        public Builder lspServerAdd(String name, LspServerParameters lspServer) {
            options.getLspServers().put(name, lspServer);
            return this;
        }

        public Builder defaultModel(String defaultModel) {
            options.setDefaultModel(defaultModel);
            return this;
        }

        /**
         * 命令前缀（默认 "/"），支持多字符（如 "::"）
         */
        public Builder commandPrefix(String commandPrefix) {
            options.setCommandPrefix(commandPrefix);
            return this;
        }

        /**
         * 子代理提及前缀（默认 "@"），支持多字符（如 "#"）
         */
        public Builder agentPrefix(String agentPrefix) {
            options.setAgentPrefix(agentPrefix);
            return this;
        }

        /**
         * 引擎实例的默认语言（不设置则用全局默认语言）。
         *
         * <p>输入指定了语言（{@link HarnessInput#locale}）时以输入为准；没有指定时用这里的值，并下传到本轮的整条链路。
         * goal / loop 等后台轮次没有输入语言，总是用它。</p>
         *
         * @since 4.2.0
         */
        public Builder locale(@Nullable Locale locale) {
            options.setLocale(locale);
            return this;
        }

        // ========== 多租户 / 服务端 ==========

        /**
         * 部署模式（在 {@code build()} 时合成该模式的缺省值；显式 setter 优先，与调用顺序无关）
         *
         * @since 4.2.0
         */
        public Builder deployMode(DeployMode deployMode) {
            this.deployMode = deployMode;
            return this;
        }

        /**
         * 是否由引擎自行初始化进程级 OS 沙盒（STANDALONE 缺省 true；SERVER 缺省 false，宿主启动时
         * 调用一次 {@code SandboxBootstrap.initOnce}）。网络白名单是进程级的，不按引擎区分。
         *
         * @since 4.2.0
         */
        public Builder sandboxSelfBootstrap(boolean sandboxSelfBootstrap) {
            options.setSandboxSelfBootstrap(sandboxSelfBootstrap);
            return explicit("sandboxSelfBootstrap", sandboxSelfBootstrap);
        }

        /**
         * 运行期是否允许修改引擎级全局配置（工具、模型、MCP、沙盒、HITL 开关）。
         * STANDALONE 缺省 true；SERVER 缺省 false：这些修改会影响共用本引擎的所有用户。
         *
         * @since 4.2.0
         */
        public Builder runtimeMutable(boolean runtimeMutable) {
            options.setRuntimeMutable(runtimeMutable);
            return explicit("runtimeMutable", runtimeMutable);
        }

        /**
         * 会话工作目录边界策略：{@link HarnessEngine#setSessionCwd} 不满足时抛 {@link SecurityException}。
         * 会话 cwd 会被加进文件工具根与 OS 沙盒写白名单，多租户下必须限制在租户根目录内。
         *
         * @since 4.2.0
         */
        public Builder cwdPolicy(Predicate<String> cwdPolicy) {
            options.setCwdPolicy(cwdPolicy);
            return this;
        }

        /**
         * 请求级作用域解析器：每次受理的输入（含 goal / loop / queue 的程序输入）都会解析一次，
         * 输入已显式携带作用域时不调用。作用域只能收窄，且是强制边界（见 {@link InputScope}）。
         *
         * @since 4.2.0
         */
        public Builder scopeResolver(InputScopeResolver scopeResolver) {
            options.setScopeResolver(scopeResolver);
            return this;
        }

        /**
         * 是否要求每轮都有作用域（SERVER 缺省 true）。开启后：解析器返回 null 或抛异常时
         * {@code handle} 返回 {@code REJECTED} + {@code RejectReason.SCOPE_UNAVAILABLE}；
         * 绕过受理的请求（如已废弃的 {@code prompt(...)}）由守卫禁用全部工具（时钟除外）。
         *
         * @since 4.2.0
         */
        public Builder scopeRequired(boolean scopeRequired) {
            options.setScopeRequired(scopeRequired);
            return explicit("scopeRequired", scopeRequired);
        }

        /**
         * 会话归属（多节点部署的单写者租约；缺省 {@link SessionOwnership#LOCAL}）。
         * 非持有节点上的受理返回 {@code REJECTED} + {@code RejectReason.NOT_OWNER}。
         *
         * @since 4.2.0
         */
        public Builder sessionOwnership(SessionOwnership sessionOwnership) {
            options.setSessionOwnership(sessionOwnership);
            return this;
        }

        /**
         * 受保护的状态子路径（相对 harnessHome，缺省 sessions / memory / channels / tasks.json / loop / goal）：
         * 模型的文件工具与 bash 都不得读写。传空列表表示不保护。
         *
         * @since 4.2.0
         */
        public Builder protectedStatePaths(List<String> protectedStatePaths) {
            options.setProtectedStatePaths(protectedStatePaths);
            return this;
        }

        /**
         * 子代理（task / task_start）执行器。缺省为引擎私有、线程上限 {@code TaskTalent.DEFAULT_MAX_THREADS}；
         * 引擎池场景建议注入一个进程级共享的有界池，避免线程数随租户数线性增长。
         * <b>注入的执行器生命周期归宿主</b>，引擎 {@code shutdown} 不会关闭它。执行器拒绝提交时，
         * 已启动的 worker 继续消化剩余子任务，全部被拒时子任务按「未启动」返回给模型。
         *
         * @since 4.2.0
         */
        public Builder taskExecutor(ExecutorService taskExecutor) {
            options.setTaskExecutor(taskExecutor);
            return this;
        }

        public HarnessEngine build() {
            Objects.requireNonNull(options.getSessionProvider(), "sessionProvider");
            options.applyDeployMode(deployMode, explicit);
            if (options.getDeployMode() == DeployMode.SERVER) {
                validateServerMode(options);
            } else {
                warnStandaloneMode(options);
            }
            warnHitlMisconfigured(options);

            HarnessEngine engine = new HarnessEngine(options, this);

            List<HarnessExtension> attached = new ArrayList<>();
            try {
                for (HarnessExtension extension : options.getExtensions()) {
                    extension.onAttach(engine);
                    attached.add(extension);
                }
            } catch (Throwable e) {
                // 半途失败：这个引擎不会交给调用方，没人能关闭它——在这里关。只对已挂接成功的扩展回调 onDetach
                // （抛出的那个不回调），再回收引擎资源；已绑定到它的扩展实例随引擎关闭可以换绑（如重试构建）
                engine.shutdown(attached);
                throw e;
            }

            // 运行期不可改全局配置时，注册表在扩展挂载完成后封口（绕过 getter 直接注册同样被拒绝）
            if (options.isRuntimeMutable() == false) {
                options.commandRegistry.seal();
                engine.agentManager.seal();
            }

            return engine;
        }

        /**
         * STANDALONE 模式的构建期提示：允许构建后再补模型（运行期可改），因此只告警不报错，
         * 免得「忘了配模型」要到首次 {@code handle} 才发现。
         */
        static boolean warnStandaloneMode(HarnessOptions options) {
            if (options.getModels().isEmpty()) {
                LOG.warn("[Harness] no model configured at build time: the first handle will fail "
                        + "unless addModel(...) is called before it (prefer Builder.modelAdd(...))");
                return true;
            }
            if (Assert.isNotEmpty(options.getDefaultModel()) && !options.hasModel(options.getDefaultModel())) {
                LOG.warn("[Harness] defaultModel not found among configured models: {}", options.getDefaultModel());
                return true;
            }
            return false;
        }

        /**
         * HITL 开关已开，但主代理工具集里没有 {@code hitl}（未加入或被禁用）时告警：
         * 两个条件缺一不生效，而且不报错。
         */
        static boolean warnHitlMisconfigured(HarnessOptions options) {
            if (options.isHitlEnabled() == false) {
                return false;
            }

            String hitl = ToolName.TOOL_HITL.getName();
            boolean listed = false;
            for (String name : options.getTools()) {
                if (name != null && ToolName.expand(name.trim()).contains(hitl)) {
                    listed = true;
                    break;
                }
            }

            if (listed == false || options.getDisallowedTools().contains(hitl)) {
                LOG.warn("[Harness] hitlEnabled=true but tool 'hitl' is not enabled for the main agent "
                        + "(add it via toolsAdd(ToolName.TOOL_HITL) or '**', and keep it out of disallowedTools); "
                        + "HITL will not take effect");
                return true;
            }
            return false;
        }

        /**
         * SERVER 模式的快速失败校验（把「第一次请求才发现」的配置错误提前到构建期）
         */
        static void validateServerMode(HarnessOptions options) {
            MountSource state = options.getStateSourceOrNull();
            if (state == null) {
                throw new IllegalStateException("SERVER deploy mode requires an explicit stateSource "
                        + "outside the workspace (e.g. db / <data>/<tenant>)");
            }
            Path stateRoot = state.getLocalRoot().orElse(null);
            if (stateRoot != null && Assert.isNotEmpty(options.getWorkspace())) {
                Path ws = Paths.get(options.getWorkspace()).toAbsolutePath().normalize();
                Path sr = stateRoot.toAbsolutePath().normalize();
                if (sr.startsWith(ws)) {
                    throw new IllegalStateException("SERVER deploy mode requires stateSource outside the workspace: " + sr);
                }
            }
            if (options.getModels().isEmpty()) {
                throw new IllegalStateException("SERVER deploy mode requires at least one model: call modelAdd(...)");
            }
            if (Assert.isNotEmpty(options.getDefaultModel()) && !options.hasModel(options.getDefaultModel())) {
                throw new IllegalStateException("defaultModel not found: " + options.getDefaultModel());
            }
            SessionOwnership ownership = options.getSessionOwnership();
            if (ownership != SessionOwnership.LOCAL && !(ownership instanceof SessionOwnership.Namespaced)) {
                LOG.warn("[Harness] SERVER deploy mode with a shared SessionOwnership without namespace: "
                        + "sessions of different tenants with the same id will contend for one lease. "
                        + "Wrap it with SessionOwnership.namespaced(tenantId, delegate)");
            }
            if (options.isSandboxEnabled() == false || options.isSandboxSystemRestrict() == false) {
                LOG.warn("[Harness] SERVER deploy mode with OS sandbox relaxed (sandboxEnabled={}, sandboxSystemRestrict={})",
                        options.isSandboxEnabled(), options.isSandboxSystemRestrict());
            }
            // 要求作用域却没有解析器：每一轮输入都会被拒绝（scope_unavailable），引擎实际不可用
            if (options.isScopeRequired() && options.getScopeResolver() == null) {
                throw new IllegalStateException("SERVER deploy mode requires a scopeResolver when scopeRequired is true: "
                        + "call scopeResolver(...) (e.g. InputScopeResolver.byPrincipal(...)), or set scopeRequired(false)");
            }
        }
    }
}