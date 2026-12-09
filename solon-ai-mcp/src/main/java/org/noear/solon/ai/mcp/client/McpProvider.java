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
package org.noear.solon.ai.mcp.client;

import org.noear.solon.ai.AiSwitchable;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.prompt.PromptProvider;
import org.noear.solon.ai.chat.resource.FunctionResource;
import org.noear.solon.ai.chat.resource.ResourcePack;
import org.noear.solon.ai.chat.resource.ResourceProvider;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.ToolProvider;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.lang.Nullable;

import java.io.Closeable;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Mcp 客户端能力面（内部接口：新旧协议实现与协商门面 {@link McpClientProvider} 共用；对外只用 {@link McpClientProvider}）
 *
 * @author noear
 * @since 4.3
 */
interface McpProvider extends AiSwitchable, ToolProvider, ResourceProvider, PromptProvider, Closeable {
    /**
     * 实际使用的协议（{@link org.noear.solon.ai.mcp.McpProtocol#LEGACY} 或 {@link org.noear.solon.ai.mcp.McpProtocol#MODERN}）；
     * 自动协商尚未完成时返回 null
     */
    @Nullable
    String getProtocol();

    /**
     * 服务描述（配置提供；未配置时返回 null）
     */
    @Nullable
    String getDescription();

    /**
     * 服务端上报的描述（旧协议取握手的 serverInfo.description；新协议的 server/discover 不含此项，返回 null）。
     *
     * <p>只读已知结果，不会为此建立连接。</p>
     */
    @Nullable
    String getServerDescription();

    /**
     * 服务端上报的使用说明（instructions）。
     *
     * <p>只读已知结果，不会为此建立连接或发请求：旧协议取握手结果；新协议取 server/discover 的结果
     * （在协商探测或第一次拉取工具列表时取得）。尚未取得时返回 null。</p>
     */
    @Nullable
    String getServerInstructions();

    /**
     * 允许工具（空表示全部）
     */
    Set<String> getAllowedTools();

    void setAllowedTools(List<String> allowedTools);

    /**
     * 禁用工具（空表示不禁）
     */
    Set<String> getDisallowedTools();

    void setDisallowedTools(List<String> disallowedTools);

    /**
     * 可用的函数工具（白名单、黑名单过滤后）
     */
    Collection<FunctionTool> getToolsActivated();

    /**
     * 资源模板
     */
    Collection<FunctionResource> getResourceTemplates();

    /**
     * 调用工具
     */
    ToolResult callTool(String name, Map<String, Object> args);

    /**
     * 读取资源
     */
    ResourcePack readResource(String uri);

    /**
     * 获取提示词
     */
    Prompt getPrompt(String name, Map<String, Object> args);

    /**
     * 清理列表缓存
     */
    void clearCache();

    /**
     * 关闭（释放连接与进程）
     */
    @Override
    void close();
}
