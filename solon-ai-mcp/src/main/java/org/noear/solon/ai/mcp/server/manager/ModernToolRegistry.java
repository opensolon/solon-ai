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

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpAsyncResponse;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.feature.McpAsyncTool;
import io.modelcontextprotocol.modern.server.feature.McpAsyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.McpChangeBroadcaster;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import org.noear.snack4.ONode;
import org.noear.solon.Utils;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.mcp.exception.McpException;
import org.noear.solon.ai.mcp.server.McpServerProperties;
import reactor.core.publisher.Mono;

import java.util.*;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * 新协议（modern）工具注册表
 *
 * <p>同时是 Solon 的原语注册表（{@link McpPrimitivesRegistry}）与 SDK 的工具仓库（{@link McpAsyncToolRepository}）。
 * 新协议的 {@code McpServer} 不可变，动态增删工具依靠仓库 + 变更广播（{@code notifications/tools/list_changed}）实现。</p>
 *
 * @author noear
 * @since 4.3
 */
public class ModernToolRegistry implements McpPrimitivesRegistry<FunctionTool>, McpAsyncToolRepository {
    /**
     * 工具名 -> 条目（按名称排序，保证 list 顺序确定）
     */
    private final Map<String, Entry> toolsMap = new ConcurrentSkipListMap<>();
    private final McpChangeBroadcaster changeBroadcaster;

    public ModernToolRegistry(McpChangeBroadcaster changeBroadcaster) {
        this.changeBroadcaster = changeBroadcaster;
    }

    @Override
    public int count() {
        return toolsMap.size();
    }

    @Override
    public Collection<FunctionTool> all() {
        List<FunctionTool> list = new ArrayList<>();
        for (Entry entry : toolsMap.values()) {
            if (entry.function != null) {
                list.add(entry.function);
            }
        }
        return list;
    }

    @Override
    public boolean contains(String toolName) {
        return toolsMap.containsKey(toolName);
    }

    @Override
    public void remove(String toolName) {
        if (toolsMap.remove(toolName) != null) {
            broadcast();
        }
    }

    @Override
    public void add(McpServerProperties serverProps, FunctionTool functionTool) {
        try {
            McpSchema.Tool definition = buildDefinition(serverProps, functionTool);

            McpAsyncTool tool = McpAsyncTool.of(definition, (ctx, request) ->
                    ModernResultConverter.callTool(serverProps, ctx, functionTool, request)
                            .map(McpAsyncResponse::result));

            toolsMap.put(functionTool.name(), new Entry(functionTool, tool));
            broadcast();
        } catch (Throwable ex) {
            throw new McpException("Tool add failed, tool: " + functionTool.name(), ex);
        }
    }

    /**
     * 添加 SDK 原生工具（可使用流式进度、多轮往返、必需客户端能力等新协议特性）
     */
    public void addNative(McpAsyncTool tool) {
        Objects.requireNonNull(tool, "tool");

        toolsMap.put(tool.definition().name(), new Entry(null, tool));
        broadcast();
    }

    /// ///////////////////
    /// McpAsyncToolRepository

    @Override
    public Mono<ToolsPage> list(McpRequestContext ctx, String cursor) {
        if (cursor != null) {
            return Mono.error(ModernResultConverter.invalidCursor(cursor));
        }

        List<McpSchema.Tool> tools = new ArrayList<>(toolsMap.size());
        for (Entry entry : toolsMap.values()) {
            tools.add(entry.tool.definition());
        }

        return Mono.just(ToolsPage.of(tools));
    }

    @Override
    public Mono<McpAsyncTool> find(McpRequestContext ctx, String name) {
        Entry entry = toolsMap.get(name);
        return entry == null ? Mono.empty() : Mono.just(entry.tool);
    }

    /// ///////////////////

    private void broadcast() {
        if (changeBroadcaster != null) {
            changeBroadcaster.broadcast(new ServerChange.ToolsListChanged());
        }
    }

    /**
     * 构建工具定义
     */
    protected McpSchema.Tool buildDefinition(McpServerProperties serverProps, FunctionTool functionTool) {
        String inSchemaJson = buildJsonSchema(functionTool).toJson();

        Map<String, Object> meta = new LinkedHashMap<>();
        if (Utils.isNotEmpty(functionTool.meta())) {
            meta.putAll(functionTool.meta());
        }

        if (functionTool.returnDirect()) {
            //新协议的 ToolAnnotations 没有 returnDirect（solon 扩展），改放在 _meta
            meta.put("returnDirect", true);
        }

        McpSchema.Tool.Builder builder = McpSchema.Tool.builder(functionTool.name(), McpJsonDefaults.getMapper(), inSchemaJson)
                .title(functionTool.title())
                .description(functionTool.description());

        if (meta.size() > 0) {
            builder.meta(meta);
        }

        String outSchemaJson = McpResultResponder.outputSchemaOf(serverProps, functionTool);
        if (outSchemaJson != null) {
            builder.outputSchema(McpJsonDefaults.getMapper(), outSchemaJson);
        }

        return builder.build();
    }

    protected ONode buildJsonSchema(FunctionTool functionTool) {
        ONode jsonSchema = new ONode();
        jsonSchema.setAll(ONode.ofJson(functionTool.inputSchema()).getObject());
        return jsonSchema;
    }

    private static class Entry {
        final FunctionTool function;
        final McpAsyncTool tool;

        Entry(FunctionTool function, McpAsyncTool tool) {
            this.function = function;
            this.tool = tool;
        }
    }
}
