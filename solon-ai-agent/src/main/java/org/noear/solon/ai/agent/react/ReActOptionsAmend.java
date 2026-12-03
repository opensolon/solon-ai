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
package org.noear.solon.ai.agent.react;

import org.noear.solon.ai.agent.AgentSystemPrompt;
import org.noear.solon.ai.agent.history.HistoryPolicy;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.ModelOptionsAmend;
import org.noear.solon.core.util.Assert;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.function.Function;

/**
 * ReAct 运行选项修正器（提供链式调用支持）
 *
 * @author noear
 * @since 3.8.1
 */
public class ReActOptionsAmend extends ModelOptionsAmend<ReActOptionsAmend, ReActInterceptor> {
    private static final Logger LOG = LoggerFactory.getLogger(ReActOptionsAmend.class);
    private final ReActOptions options;

    public ReActOptionsAmend(ReActOptions options) {
        super(options.getModelOptions());
        this.options = options;
    }

    // --- Setter Methods (Fluent) ---

    public ReActOptionsAmend role(String role) {
        Assert.notNull(role, "role");
        options.setRole(role);
        return this;
    }

    public ReActOptionsAmend instruction(String instruction) {
        Assert.notNull(instruction, "instruction");
        options.setInstruction(instruction);
        return this;
    }

    public ReActOptionsAmend systemPrompt(AgentSystemPrompt<ReActTrace> systemPrompt) {
        Assert.notNull(systemPrompt, "systemPrompt");
        options.setSystemPrompt(systemPrompt);
        return this;
    }

    public ReActOptionsAmend locale(Locale locale){
        Assert.notNull(locale, "locale");
        options.setLocale(locale);
        return this;
    }

    public ReActOptionsAmend chatModel(ChatModel chatModel){
        Assert.notNull(chatModel, "chatModel");
        options.setChatModel(chatModel);
        return this;
    }

    /**
     * 设置请求级属性（仅框架与拦截器可见，不会并入工具调用参数；与 toolContext 不同）
     *
     * @since 4.2.0
     */
    public ReActOptionsAmend attrPut(String key, Object value) {
        Assert.notNull(key, "key");
        options.setAttr(key, value);
        return this;
    }

    /**
     * 配置容错策略
     *
     * @param maxRetries   最大重试次数
     */
    public ReActOptionsAmend retryConfig(int maxRetries) {
        options.setRetryConfig(maxRetries);
        return this;
    }

    /**
     * 配置容错策略
     *
     * @param maxRetries   最大重试次数
     * @param retryDelayMs 重试延迟（毫秒）
     */
    public ReActOptionsAmend retryConfig(int maxRetries, long retryDelayMs) {
        options.setRetryConfig(maxRetries, retryDelayMs);
        return this;
    }


    /**
     * 设置会话回溯窗口大小（控制短期记忆深度）
     */
    public ReActOptionsAmend sessionWindowSize(int sessionWindowSize) {
        options.setSessionWindowSize(sessionWindowSize);
        return this;
    }

    /**
     * 设置本轮的会话历史策略（null 表示 simple；只对新任务生效，续流不加载历史）
     *
     * @since 4.2.0
     */
    public ReActOptionsAmend historyPolicy(HistoryPolicy historyPolicy) {
        options.setHistoryPolicy(historyPolicy);
        return this;
    }

    /**
     * 设置单次任务最大推理回合数（0 或负数表示不限）
     */
    public ReActOptionsAmend maxTurns(int val) {
        if (LOG.isDebugEnabled()) {
            LOG.debug("ReAct maxTurns amended to: {}", val);
        }
        options.setMaxTurns(val);
        return this;
    }

    public int getMaxTurns() {
        return options.getMaxTurns();
    }

    /**
     * @deprecated 4.2.1 此方法已无用
     */
    @Deprecated
    public ReActOptionsAmend autoRethink(boolean val) {
        return this;
    }

    public ReActOptionsAmend outputSchema(String val) {
        options.setOutputSchema(val);
        return this;
    }

    public ReActOptionsAmend planningMode(boolean planningMode) {
        options.setPlanningMode(planningMode);
        return this;
    }

    public ReActOptionsAmend planningInstruction(String instruction) {
        options.setPlanningInstructionProvider(t -> instruction);
        return this;
    }

    public ReActOptionsAmend planningInstruction(Function<ReActTrace, String> provider) {
        options.setPlanningInstructionProvider(provider);
        return this;
    }

    public ReActOptionsAmend feedbackMode(boolean feedbackMode) {
        options.setFeedbackMode(feedbackMode);
        return this;
    }

    public ReActOptionsAmend feedbackDescription(String description) {
        options.setFeedbackDescriptionProvider(t -> description);
        return this;
    }

    public ReActOptionsAmend feedbackDescription(Function<ReActTrace, String> provider) {
        options.setFeedbackDescriptionProvider(provider);
        return this;
    }

    public ReActOptionsAmend feedbackReasonDescription(String description) {
        options.setFeedbackReasonDescriptionProvider(t -> description);
        return this;
    }

    public ReActOptionsAmend feedbackReasonDescription(Function<ReActTrace, String> provider) {
        options.setFeedbackReasonDescriptionProvider(provider);
        return this;
    }

    public ReActOptionsAmend interceptorAdd(ReActInterceptor interceptor) {
        options.getModelOptions().interceptorAdd(interceptor);
        return this;
    }

    public ReActOptionsAmend interceptorAdd(ReActInterceptor interceptor, int index) {
        options.getModelOptions().interceptorAdd(index, interceptor);
        return this;
    }
}