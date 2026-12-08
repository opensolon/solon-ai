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

import org.noear.solon.ai.agent.react.AbsReActInterceptor;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.task.ToolExchanger;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.tool.ToolCall;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.harness.i18n.HarnessI18n;
import org.noear.solon.ai.talents.cli.TerminalTalent;
import org.noear.solon.ai.talents.memory.MemoryIndex;
import org.noear.solon.ai.talents.memory.MemoryScope;
import org.noear.solon.ai.talents.memory.MemoryStore;
import org.noear.solon.ai.talents.memory.MemoryTalent;
import org.noear.solon.core.util.Assert;
import org.noear.solon.lang.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 记忆拦截器（与 {@link MemoryTalent} 成对挂到代理上）
 *
 * <ul>
 *   <li><b>索引更新</b>：每步推理前，若记忆在后台有改动（代数变化），重读各作用域索引，与模型当前看到的版本比较，
 *   不同就追加一条更新消息（只进工作记忆）。代理自己写记忆不触发（写完后静默同步可见版本：它知道自己写了什么）。</li>
 *   <li><b>后台提取</b>（只有主代理的那一份）：一轮正常结束后，把本轮新消息交给调度器。</li>
 * </ul>
 *
 * @author noear
 * @since 4.3.0
 */
final class MemoryInterceptor extends AbsReActInterceptor {
    private static final Logger LOG = LoggerFactory.getLogger(MemoryInterceptor.class);

    /** 注入消息的来源标记 */
    static final String MESSAGE_SOURCE = "memory_index";
    /** 本次运行已看过的记忆代数（记在提示词属性上） */
    static final String ATTR_SEEN_GENERATION = "memory.seenGeneration";

    private final HarnessMemory memory;
    private final boolean main;
    /** 本轮第一条新消息（按对象身份找回本轮新增的部分；压缩掉了就取全部） */
    private final Map<ReActTrace, ChatMessage> runAnchors = Collections.synchronizedMap(new WeakHashMap<>());

    MemoryInterceptor(HarnessMemory memory, boolean main) {
        this.memory = memory;
        this.main = main;
    }

    @Override
    public boolean isEnabled() {
        return memory.getTalent().isEnabled();
    }

    @Override
    public void onAgentStart(ReActTrace trace) {
        Prompt prompt = trace.getOriginalPrompt();
        if (prompt != null) {
            prompt.attrPut(ATTR_SEEN_GENERATION, memory.getGeneration());
        }

        if (main && trace.getWorkingMemory() != null) {
            List<ChatMessage> messages = trace.getWorkingMemory().getMessages();
            int own = prompt == null || prompt.getMessages() == null ? 1 : Math.max(1, prompt.getMessages().size());
            int start = messages.size() - own;
            if (start >= 0 && start < messages.size()) {
                runAnchors.put(trace, messages.get(start));
            }
        }
    }

    @Override
    public void onReasonStart(ReActTrace trace, StringBuilder systemPromptBuf) {
        if (trace.getWorkingMemory() == null || hasOpenToolCalls(trace)) {
            return;
        }
        Prompt prompt = trace.getOriginalPrompt();
        if (prompt == null) {
            return;
        }

        long now = memory.getGeneration();
        Object seen = prompt.attrs().get(ATTR_SEEN_GENERATION);
        if (seen instanceof Number && ((Number) seen).longValue() == now) {
            return;
        }
        prompt.attrPut(ATTR_SEEN_GENERATION, now);

        try {
            Map<String, String> visible = visibleOf(prompt);
            if (visible == null) {
                return; // 才能本次没有注入（未激活），无从比较
            }
            MemoryTalent talent = memory.getTalent();
            MemoryStore store = talent.getStore();
            for (MemoryScope scope : store.getScopes()) {
                MemoryIndex index = store.loadIndex(scope);
                if (index.getVersion().equals(visible.get(scope.name()))) {
                    continue;
                }
                visible.put(scope.name(), index.getVersion());
                ChatMessage message = ChatMessage.ofUser(talent.renderIndexUpdate(index, HarnessI18n.localeOf(trace)));
                message.addMetadata("source", MESSAGE_SOURCE);
                trace.getWorkingMemory().addMessage(message);
            }
            prompt.attrPut(MemoryTalent.ATTR_RUN_INDEX, visible);
        } catch (Throwable e) {
            LOG.warn("Memory index update check failed: {}", e.getMessage());
        }
    }

    @Override
    public void onActionEnd(ReActTrace trace, Collection<ToolExchanger> toolCalls) {
        if (toolCalls == null || toolCalls.isEmpty()) {
            return;
        }
        boolean wrote = false;
        for (ToolExchanger ex : toolCalls) {
            ToolResult result = ex.getToolResult();
            if (result != null && result.isError() == false && isMemoryWrite(ex.getToolName(), ex.getArgs())) {
                wrote = true;
                break;
            }
        }
        if (wrote == false) {
            return;
        }

        // 自己写的：静默同步可见版本，不再当作后台变化通知
        Prompt prompt = trace.getOriginalPrompt();
        if (prompt == null) {
            return;
        }
        try {
            Map<String, String> visible = visibleOf(prompt);
            if (visible != null) {
                MemoryStore store = memory.getTalent().getStore();
                for (MemoryScope scope : store.getScopes()) {
                    visible.put(scope.name(), store.loadIndex(scope).getVersion());
                }
                prompt.attrPut(MemoryTalent.ATTR_RUN_INDEX, visible);
            }
        } catch (Throwable e) {
            LOG.debug("Memory index sync failed: {}", e.getMessage());
        }
    }

    @Override
    public void onAgentEnd(ReActTrace trace) {
        ChatMessage anchor = runAnchors.remove(trace);
        if (main == false || trace.isAbnormal() || trace.isCancelled() || trace.getSession() == null
                || trace.getWorkingMemory() == null) {
            return;
        }

        try {
            List<ChatMessage> all = trace.getWorkingMemory().getMessages();
            int from = 0;
            if (anchor != null) {
                for (int i = 0; i < all.size(); i++) {
                    if (all.get(i) == anchor) {
                        from = i;
                        break;
                    }
                }
            }
            List<ChatMessage> fresh = new ArrayList<>(all.subList(from, all.size()));
            memory.onTurnEnd(trace.getSession().getSessionId(), fresh, wroteMemory(fresh));
        } catch (Throwable e) {
            LOG.warn("Memory extraction scheduling failed: {}", e.getMessage());
        }
    }

    /** 本轮是否直接写过记忆（write / edit / rm 作用于记忆目录） */
    static boolean wroteMemory(List<ChatMessage> messages) {
        for (ChatMessage m : messages) {
            if (m instanceof AssistantMessage && Assert.isNotEmpty(((AssistantMessage) m).getToolCalls())) {
                for (ToolCall call : ((AssistantMessage) m).getToolCalls()) {
                    if (isMemoryWrite(call.getName(), call.getArguments())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    static boolean isMemoryWrite(@Nullable String toolName, @Nullable Map<String, Object> args) {
        if (args == null || (TerminalTalent.TOOL_WRITE.equals(toolName) == false
                && TerminalTalent.TOOL_EDIT.equals(toolName) == false
                && TerminalTalent.TOOL_RM.equals(toolName) == false)) {
            return false;
        }
        Object path = args.get("file_path");
        return path instanceof String && MemoryScope.of((String) path) != null;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Map<String, String> visibleOf(Prompt prompt) {
        Object v = prompt.attrs().get(MemoryTalent.ATTR_RUN_INDEX);
        if (v instanceof Map) {
            return new LinkedHashMap<>((Map<String, String>) v);
        }
        return null;
    }

    private static boolean hasOpenToolCalls(ReActTrace trace) {
        List<ChatMessage> messages = trace.getWorkingMemory().getMessages();
        if (messages.isEmpty()) {
            return false;
        }
        ChatMessage last = messages.get(messages.size() - 1);
        return last instanceof AssistantMessage && Assert.isNotEmpty(((AssistantMessage) last).getToolCalls());
    }
}
