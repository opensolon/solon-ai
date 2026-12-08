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
package org.noear.solon.ai.mcp.server.manager;

import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpAsyncResponse;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.feature.McpAsyncPrompt;
import io.modelcontextprotocol.modern.server.feature.McpAsyncPromptRepository;
import io.modelcontextprotocol.modern.server.feature.McpChangeBroadcaster;
import io.modelcontextprotocol.modern.server.feature.PromptsPage;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import org.noear.solon.Utils;
import org.noear.solon.ai.chat.prompt.FunctionPrompt;
import org.noear.solon.ai.mcp.exception.McpException;
import org.noear.solon.ai.mcp.server.McpServerProperties;
import org.noear.solon.ai.util.ParamDesc;
import reactor.core.publisher.Mono;

import java.util.*;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * 新协议（modern）提示词注册表
 *
 * <p>同时是 Solon 的原语注册表与 SDK 的提示词仓库。</p>
 *
 * @author noear
 * @since 4.3
 */
public class ModernPromptRegistry implements McpPrimitivesRegistry<FunctionPrompt>, McpAsyncPromptRepository {
    private final Map<String, Entry> promptsMap = new ConcurrentSkipListMap<>();
    private final McpChangeBroadcaster changeBroadcaster;

    public ModernPromptRegistry(McpChangeBroadcaster changeBroadcaster) {
        this.changeBroadcaster = changeBroadcaster;
    }

    @Override
    public int count() {
        return promptsMap.size();
    }

    @Override
    public Collection<FunctionPrompt> all() {
        List<FunctionPrompt> list = new ArrayList<>();
        for (Entry entry : promptsMap.values()) {
            if (entry.function != null) {
                list.add(entry.function);
            }
        }
        return list;
    }

    @Override
    public boolean contains(String promptName) {
        return promptsMap.containsKey(promptName);
    }

    @Override
    public void remove(String promptName) {
        if (promptsMap.remove(promptName) != null) {
            broadcast();
        }
    }

    @Override
    public void add(McpServerProperties serverProps, FunctionPrompt functionPrompt) {
        try {
            List<McpSchema.PromptArgument> arguments = new ArrayList<>();
            for (ParamDesc p1 : functionPrompt.params()) {
                arguments.add(McpSchema.PromptArgument.builder(p1.name())
                        .description(p1.description())
                        .required(p1.required())
                        .build());
            }

            McpSchema.Prompt.Builder builder = McpSchema.Prompt.builder(functionPrompt.name())
                    .title(functionPrompt.title())
                    .description(functionPrompt.description())
                    .arguments(arguments);

            if (Utils.isNotEmpty(functionPrompt.meta())) {
                builder.meta(functionPrompt.meta());
            }

            McpAsyncPrompt prompt = McpAsyncPrompt.of(builder.build(), (ctx, request) ->
                    ModernResultConverter.getPrompt(serverProps, ctx, functionPrompt, request)
                            .map(McpAsyncResponse::result));

            promptsMap.put(functionPrompt.name(), new Entry(functionPrompt, prompt));
            broadcast();
        } catch (Throwable ex) {
            throw new McpException("Prompt add failed, prompt: " + functionPrompt.name(), ex);
        }
    }

    /**
     * 添加 SDK 原生提示词（可使用多轮往返、补全等新协议特性）
     */
    public void addNative(McpAsyncPrompt prompt) {
        Objects.requireNonNull(prompt, "prompt");

        promptsMap.put(prompt.definition().name(), new Entry(null, prompt));
        broadcast();
    }

    /// ///////////////////
    /// McpAsyncPromptRepository

    @Override
    public Mono<PromptsPage> list(McpRequestContext ctx, String cursor) {
        if (cursor != null) {
            return Mono.error(ModernResultConverter.invalidCursor(cursor));
        }

        List<McpSchema.Prompt> list = new ArrayList<>(promptsMap.size());
        for (Entry entry : promptsMap.values()) {
            list.add(entry.prompt.definition());
        }

        return Mono.just(PromptsPage.of(list));
    }

    @Override
    public Mono<McpAsyncPrompt> find(McpRequestContext ctx, String name) {
        Entry entry = promptsMap.get(name);
        return entry == null ? Mono.empty() : Mono.just(entry.prompt);
    }

    /// ///////////////////

    private void broadcast() {
        if (changeBroadcaster != null) {
            changeBroadcaster.broadcast(new ServerChange.PromptsListChanged());
        }
    }

    private static class Entry {
        final FunctionPrompt function;
        final McpAsyncPrompt prompt;

        Entry(FunctionPrompt function, McpAsyncPrompt prompt) {
            this.function = function;
            this.prompt = prompt;
        }
    }
}
