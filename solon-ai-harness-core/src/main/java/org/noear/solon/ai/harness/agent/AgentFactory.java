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

import org.noear.solon.ai.agent.AgentSystemPrompt;
import org.noear.solon.ai.agent.react.ReActAgent;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.harness.HarnessExtension;
import org.noear.solon.ai.harness.permission.PermissionContext;
import org.noear.solon.ai.harness.scope.ScopeGuardInterceptor;
import org.noear.solon.ai.talents.gateway.McpGatewayTalent;

import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.talents.cli.TerminalTalentProxy;
import org.noear.solon.core.util.Assert;
import org.noear.solon.lang.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 代理工厂
 *
 * @author noear 2026/3/20 created
 */
public class AgentFactory {
    private static final Logger LOG = LoggerFactory.getLogger(AgentFactory.class);
    /** 已移除的 generate 只告警一次（每次构建代理都会走到，避免刷屏） */
    private static final AtomicBoolean GENERATE_REMOVED_WARNED = new AtomicBoolean();
    /** 已去掉的 code（CODE.md 机制）只告警一次 */
    private static final AtomicBoolean CODE_REMOVED_WARNED = new AtomicBoolean();
    /** 已去掉的 lsp 只告警一次 */
    private static final AtomicBoolean LSP_REMOVED_WARNED = new AtomicBoolean();

    /**
     * 根据定义生成代理
     */
    public static ReActAgent.Builder create(HarnessEngine engine, AgentDefinition agentDefinition) {
        return create(engine, agentDefinition, null);
    }

    /**
     * 根据定义生成代理
     */
    public static ReActAgent.Builder create(HarnessEngine engine, AgentDefinition agentDefinition, @Nullable String sessionModel) {
        final String selectedModel;

        if (Assert.isEmpty(agentDefinition.getModel())) {
            //如果没有配置指定，则用会话选中的
            selectedModel = sessionModel;
        } else {
            selectedModel = agentDefinition.getModel();
        }

        ChatModel chatModel = engine.getChatModelOrDefault(selectedModel);
        AgentDefinition.Metadata metadata = agentDefinition.getMetadata();
        boolean isMain = AgentDefinition.AGENT_MAIN.equals(agentDefinition.getMetadata().getName());
        ReActAgent.Builder builder = ReActAgent.of(chatModel);

        builder.name(agentDefinition.getName());
        builder.retryConfig(engine.getModelRetries(), 1000L);
        // 代理定义里配了正数就用它，否则沿用引擎的值（缺省 0 不限）
        Integer agentMaxTurns = metadata.getMaxTurns();
        builder.maxTurns(agentMaxTurns != null && agentMaxTurns > 0 ? agentMaxTurns : engine.getMaxTurns());
        builder.sessionWindowSize(engine.getSessionWindowSize());
        builder.defaultInterceptorAdd(engine.getCompressionInterceptor());
        builder.defaultInterceptorAdd(9, engine.getStopLoopInterceptor());
        // 作用域守卫：主/子代理都常驻且最先执行（早于 HITL）
        builder.defaultInterceptorAdd(ScopeGuardInterceptor.INDEX, new ScopeGuardInterceptor((server, t) -> {
            McpGatewayTalent mcp = engine.getMcpGatewayTalent();
            return mcp == null ? Collections.<String>emptyList() : mcp.getServersOfTool(server, t);
        }, t -> engine.getExtensions().stream().anyMatch(e -> e.getToolNames().contains(t)), engine::isScopeRequired));

        if (Assert.isNotEmpty(agentDefinition.getSystemPrompt())) {
            builder.systemPrompt(systemPromptOf(agentDefinition));
        }

        // 引擎语言就是代理的默认语言：不经 handle、直接用代理的请求不带语言时也按它。
        // 引擎语言只在 Builder 上设置、构建后不变，缓存的主代理不会过期。
        if (engine.getLocale() != null) {
            builder.locale(engine.getLocale());
        }

        if (Assert.isNotEmpty(engine.getWorkspace())) {
            builder.defaultToolContextPut(HarnessEngine.ATTR_CWD, engine.getWorkspace());
        }

        // 项目规范（AGENTS.md）：与工具无关，所有代理都挂（代理定义里没有单独的开关；整体关闭用 Builder.projectRulesEnabled(false)）。
        // 最先挂：才能指令按挂载顺序拼接，内容稳定的放前面，利于提示词缓存。
        // 走才能而不是拼进 systemPrompt：每次运行现读，且角色段被整段替换（子代理正文 / HarnessInput.systemPrompt）也不会丢
        // 拦截器成对挂：运行中途的规范变更以消息追加，read / ls 读到子目录时按需加载该处的规范
        if (engine.getProjectRulesTalent() != null) {
            builder.defaultTalentAdd(engine.getProjectRulesTalent());
            builder.defaultInterceptorAdd(engine.getProjectRulesTalent().getInterceptor());
        }

        if (Assert.isNotEmpty(metadata.getTools())) {
            TerminalTalentProxy terminalTalentProxy = new TerminalTalentProxy(engine.getTerminalTalent());

            for (String toolName : metadata.getTools()) {
                for (String t1 : ToolName.expand(toolName)) {
                    toolAddDo(engine, builder, terminalTalentProxy, metadata, t1, isMain);
                }
            }

            if (terminalTalentProxy.isEmpty() == false) {
                builder.defaultTalentAdd(terminalTalentProxy);
            }

            builder.defaultTalentAdd(engine.getClockTalent());
        }

        // 无条件回调：扩展自己在 setEnabled 里把开关传播给子组件（Talent/Interceptor/Command），
        // 因此「挂上但处于停用」比「不挂」更容易在运行期恢复（不挂就再也挂不回来了）。
        for (HarnessExtension extension : engine.getExtensions()) {
            extension.onAgentBuild(engine, agentDefinition.getName(), builder);
        }

        // 注入 Agent 级权限 delta（仅 agent 自身的规则，不含全局规则）
        // 主代理：HITL 策略在 evaluate 时通过 trace.getOptions().getAttrAs 读取并合并（ask 弹审批卡）
        // 子代理：不挂 HITL，由权限守卫在执行前判定（deny 与 ask 都拒绝）
        if (metadata.hasPermissionRules()) {
            PermissionContext agentCtx = PermissionContext.create().addRules(metadata.getPermissionRules());
            builder.attr(PermissionContext.ATTR_KEY, agentCtx);

            if (isMain == false) {
                builder.defaultInterceptorAdd(AgentPermissionGuard.INDEX,
                        new AgentPermissionGuard(agentCtx, engine.getSkillCatalog()));
            }
        }

        // 定义里的推理强度作为代理的缺省档位：请求显式写的档位仍会覆盖它（委派时的取舍见 TaskTalent）
        final String effort = agentDefinition.getEffort();

        builder.modelOptions(o -> {
            if (effort != null) {
                o.reasoning_effort(effort);
            }

            if (engine.getCacheControl() != null && chatModel.getConfig().getCacheControl() == null) {
                o.cacheControl(engine.getCacheControl());
            }

            o.httpCustomizeAdd(http -> {
                if (Assert.isNotEmpty(engine.getUserAgent())) {
                    http.userAgent(engine.getUserAgent());
                }

                if (engine.getHttpProxy() != null) {
                    http.proxy(engine.getHttpProxy());
                }

                if (engine.getHttpCustomize() != null) {
                    engine.getHttpCustomize().accept(http);
                }
            });
        });

        return builder;
    }

    /**
     * 系统提示词模板：内置子代理在每轮推理时按本轮语言取正文（{@link BuiltinAgentI18n}），其它定义原样使用。
     *
     * <p>语言不在构建时定：会话有上一轮轨迹时，智能体从上一轮的 options 起步（模板一并沿用），
     * 只有语言按本轮重定；模板自己不带语言，提示词才会与协议指令始终同一语言（见 {@code AgentSystemPrompt}）。</p>
     */
    private static AgentSystemPrompt<ReActTrace> systemPromptOf(AgentDefinition definition) {
        if (BuiltinAgentI18n.isBuiltin(definition)) {
            return trace -> BuiltinAgentI18n.systemPromptOf(definition,
                    trace.getOptions() == null ? null : trace.getOptions().getLocale());
        }

        return trace -> definition.getSystemPrompt();
    }

    private static void toolAddDo(HarnessEngine engine, ReActAgent.Builder builder, TerminalTalentProxy terminalTalentProxy, AgentDefinition.Metadata metadata, String toolName, boolean isMain) {
        //当前禁止
        if (metadata.getDisallowedTools().contains(toolName)) {
            return;
        }

        //全局禁止
        if (engine.getDisallowedTools().contains(toolName)) {
            return;
        }

        switch (toolName) {
            case "edit": {
                ToolName.runtimeNamesOf(toolName).forEach(terminalTalentProxy::addTools);

                toolAddDo(engine, builder, terminalTalentProxy, metadata, "read", isMain);
                toolAddDo(engine, builder, terminalTalentProxy, metadata, "write", isMain);
                break;
            }
            case "read":
            case "write":
            case "rm":
            case "glob":
            case "grep":
            case "ls":
            case "list":
            case "bash": {
                // 终端工具的运行时名与作用域守卫共用 ToolName 的同一份映射
                ToolName.runtimeNamesOf(toolName).forEach(terminalTalentProxy::addTools);
                break;
            }
            case "todoread":
            case "todowrite":
            case "todo": {
                todoToolAddDo(metadata, builder, engine);
                break;
            }
            case "webfetch": {
                builder.defaultTalentAdd(engine.getWebfetchTalent());
                break;
            }
            case "websearch": {
                builder.defaultTalentAdd(engine.getWebsearchTalent());
                break;
            }
            case "codesearch": {
                builder.defaultTalentAdd(engine.getCodeSearchTalent());
                break;
            }
            case "skill": {
                builder.defaultTalentAdd(engine.getSkillTalent());
                break;
            }
            case "subagent":
            case "task": {
                engine.getTaskTalent().setEnabled(engine.isTaskEnabled());

                builder.defaultTalentAdd(engine.getTaskTalent());
                // 后台子任务（task_start）跟着这一轮走：每次运行开始与结束时收尾
                builder.defaultInterceptorAdd(engine.getTaskTalent().getInterceptor());
                break;
            }
            case "generate": {
                // 4.2.0 已移除（生成子代理改为委派 general 并在 prompt 里写明角色）；旧定义里写了它只告警、不装配
                if (GENERATE_REMOVED_WARNED.compareAndSet(false, true)) {
                    LOG.warn("Tool 'generate' was removed in 4.2.0 and is ignored (agent: {}); "
                            + "delegate to 'general' with role instructions in the task prompt instead", metadata.getName());
                }
                break;
            }

            //-------


            case "code": {
                // 4.3.0 已去掉（CODE.md 机制与 AGENTS.md 重复，且每轮扫描工作区、要求模型先读文件）；旧定义里写了它只告警、不装配
                if (CODE_REMOVED_WARNED.compareAndSet(false, true)) {
                    LOG.warn("Tool 'code' (CODE.md) was removed in 4.3.0 and is ignored (agent: {}); "
                            + "put project instructions in AGENTS.md instead", metadata.getName());
                }
                break;
            }
            case "mcp": {
                builder.defaultTalentAdd(engine.getMcpGatewayTalent());
                break;
            }
            case "restapi": //兼容旧的代号
            case "openapi": {
                builder.defaultTalentAdd(engine.getOpenApiGatewayTalent());
                break;
            }
            case "lsp": {
                // 4.3.0 已去掉（语言服务器的缓存与状态同步误报多，改由模型运行项目的编译/检查命令）；旧定义里写了它只告警、不装配
                if (LSP_REMOVED_WARNED.compareAndSet(false, true)) {
                    LOG.warn("Tool 'lsp' was removed in 4.3.0 and is ignored (agent: {}); "
                            + "run the project's build/check commands via bash instead", metadata.getName());
                }
                break;
            }
            case "hitl": {
                //仅主代理支持
                if (isMain == false) {
                    if (LOG.isDebugEnabled()) {
                        LOG.debug("子代理[{}]不挂载 hitl：HITL 仅限主代理", metadata.getName());
                    }
                    return;
                }

                engine.getHitlInterceptor().setEnabled(engine.isHitlEnabled());

                builder.defaultInterceptorAdd(engine.getHitlInterceptor());
                break;
            }
        }
    }

    private static void todoToolAddDo(AgentDefinition.Metadata metadata, ReActAgent.Builder builder, HarnessEngine engine) {
        if (metadata.isPrimary()) {
            //主代理，用文件模式
            builder.defaultTalentAdd(engine.getTodoTalent());
        } else {
            //次代理，用内存模式
            builder.planningMode(true);
        }
    }
}