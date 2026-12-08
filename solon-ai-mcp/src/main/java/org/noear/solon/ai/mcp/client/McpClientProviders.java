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

import org.noear.snack4.ONode;
import org.noear.solon.Utils;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.ToolProvider;
import org.noear.solon.ai.mcp.McpChannel;
import org.noear.solon.ai.mcp.McpProtocol;
import org.noear.solon.ai.chat.prompt.FunctionPrompt;
import org.noear.solon.ai.chat.prompt.PromptProvider;
import org.noear.solon.ai.chat.resource.FunctionResource;
import org.noear.solon.ai.chat.resource.ResourceProvider;
import org.noear.solon.core.util.Assert;
import org.noear.solon.core.util.ResourceUtil;
import org.noear.solon.net.http.HttpTimeout;

import java.io.Closeable;
import java.io.IOException;
import java.net.URL;
import java.util.*;

/**
 * Mcp 提供者集合（用于对接 mcpServers 配置）
 *
 * @author noear
 * @since 3.3
 */
public class McpClientProviders implements ToolProvider, ResourceProvider, PromptProvider, Closeable {
    private final Map<String, McpClientProvider> providers;
    private final Map<String, ModernMcpClientProvider> modernProviders;

    public McpClientProviders(Map<String, McpClientProvider> providers) {
        this(providers, new HashMap<>());
    }

    /**
     * @since 4.3
     */
    public McpClientProviders(Map<String, McpClientProvider> providers, Map<String, ModernMcpClientProvider> modernProviders) {
        this.providers = providers;
        this.modernProviders = modernProviders;
    }

    /**
     * 获取所有提供者（旧协议）
     */
    public Map<String, McpClientProvider> getProviders() {
        return Collections.unmodifiableMap(providers);
    }

    /**
     * 获取提供者（旧协议）
     *
     * @param key 服务名
     */
    public McpClientProvider getProvider(String key) {
        return providers.get(key);
    }

    /**
     * 获取所有新协议提供者（protocol=modern）
     *
     * @since 4.3
     */
    public Map<String, ModernMcpClientProvider> getModernProviders() {
        return Collections.unmodifiableMap(modernProviders);
    }

    /**
     * 获取新协议提供者（protocol=modern）
     *
     * @param key 服务名
     * @since 4.3
     */
    public ModernMcpClientProvider getModernProvider(String key) {
        return modernProviders.get(key);
    }

    /**
     * 数量（新旧协议合计）
     */
    public int size() {
        return providers.size() + modernProviders.size();
    }

    /**
     * 关闭
     */
    @Override
    public void close() throws IOException {
        for (Map.Entry<String, McpClientProvider> entry : providers.entrySet()) {
            entry.getValue().close();
        }

        for (Map.Entry<String, ModernMcpClientProvider> entry : modernProviders.entrySet()) {
            entry.getValue().close();
        }
    }

    /**
     * 获取工具
     */
    @Override
    public Collection<FunctionTool> getTools() {
        List<FunctionTool> tools = new ArrayList<>();
        for (Map.Entry<String, McpClientProvider> entry : providers.entrySet()) {
            tools.addAll(entry.getValue().getTools());
        }
        for (Map.Entry<String, ModernMcpClientProvider> entry : modernProviders.entrySet()) {
            tools.addAll(entry.getValue().getTools());
        }
        return tools;
    }

    /**
     * 获取提示语
     */
    @Override
    public Collection<FunctionPrompt> getPrompts() {
        List<FunctionPrompt> prompts = new ArrayList<>();
        for (Map.Entry<String, McpClientProvider> entry : providers.entrySet()) {
            prompts.addAll(entry.getValue().getPrompts());
        }
        for (Map.Entry<String, ModernMcpClientProvider> entry : modernProviders.entrySet()) {
            prompts.addAll(entry.getValue().getPrompts());
        }
        return prompts;
    }

    /**
     * 获取资源
     */
    @Override
    public Collection<FunctionResource> getResources() {
        List<FunctionResource> resources = new ArrayList<>();
        for (Map.Entry<String, McpClientProvider> entry : providers.entrySet()) {
            resources.addAll(entry.getValue().getResources());
        }
        for (Map.Entry<String, ModernMcpClientProvider> entry : modernProviders.entrySet()) {
            resources.addAll(entry.getValue().getResources());
        }
        return resources;
    }


    /// /////////////////


    /**
     * 根据 mcpServers 配置解析出参数
     *
     * @param uri 配置资源地址
     */
    public static Map<String, McpServerParameters> parseMcpServers(String uri) throws IOException {
        Assert.notEmpty(uri, "uri is empty");

        URL res = ResourceUtil.findResource(uri);
        String json = ResourceUtil.getResourceAsString(res);
        ONode jsonDom = ONode.ofJson(json);

        return parseMcpServers(jsonDom);
    }

    /**
     * 根据 mcpServers 配置解析出参数
     *
     * @param configDom 配置文档
     */
    public static Map<String, McpServerParameters> parseMcpServers(ONode configDom) throws IOException {
        Assert.notNull(configDom, "configDom is null");

        ONode mcpServersNode = configDom.getOrNull("mcpServers");
        if (mcpServersNode == null) {
            mcpServersNode = configDom;
        }

        Map<String, McpServerParameters> mcpServers = mcpServersNode
                .toBean(new HashMap<String, McpServerParameters>() {
                }.getClass());

        return mcpServers;
    }

    /**
     * 根据 mcpServers 配置加载客户端
     *
     * @param uri 配置资源地址
     */
    public static McpClientProviders fromMcpServers(String uri) throws IOException {
        Map<String, McpServerParameters> mcpServers = parseMcpServers(uri);

        return fromMcpServers(mcpServers);
    }

    /**
     * 根据 mcpServers 配置加载客户端
     *
     * @param configDom 配置文档
     */
    public static McpClientProviders fromMcpServers(ONode configDom) throws IOException {
        Map<String, McpServerParameters> mcpServers = parseMcpServers(configDom);

        return fromMcpServers(mcpServers);
    }

    /**
     * 根据 mcpServers 配置加载客户端
     *
     * @param mcpServers 配置集合
     */
    public static McpClientProviders fromMcpServers(Map<String, McpServerParameters> mcpServers) throws IOException {
        Map<String, McpClientProvider> mcpClients = new HashMap<>();
        Map<String, ModernMcpClientProvider> modernClients = new HashMap<>();

        if (Utils.isNotEmpty(mcpServers)) {
            for (Map.Entry<String, McpServerParameters> kv : mcpServers.entrySet()) {
                if (kv.getValue().isEnabled()) {
                    if (McpProtocol.isModern(kv.getValue().getProtocol())) {
                        modernClients.put(kv.getKey(), fromModernMcpServer(kv.getValue()));
                    } else {
                        McpClientProvider mcpClient = fromMcpServer(kv.getValue());
                        mcpClients.put(kv.getKey(), mcpClient);
                    }
                }
            }
        }

        return new McpClientProviders(mcpClients, modernClients);
    }

    /**
     * 根据 serverParameters 配置加载新协议客户端（protocol=modern）
     *
     * @param serverParameters 配置参数
     * @since 4.3
     */
    public static ModernMcpClientProvider fromModernMcpServer(McpServerParameters serverParameters) {
        Assert.notNull(serverParameters, "serverParameters is null");

        String type = serverParameters.getTypeOrTransport();

        if (Utils.isEmpty(type)) {
            type = Utils.isNotEmpty(serverParameters.getUrl()) ? McpChannel.STREAMABLE : McpChannel.STDIO;
        }

        ModernMcpClientProvider.Builder builder = ModernMcpClientProvider.builder();

        builder.channel(type);
        builder.description(serverParameters.getDescription());

        if (McpChannel.STDIO.equalsIgnoreCase(type)) {
            builder.command(serverParameters.getCommand());
            builder.args(serverParameters.getArgs());
            builder.env(serverParameters.getEnv());
        } else {
            builder.url(serverParameters.getUrl());
            builder.headers(serverParameters.getEnv());
            builder.headers(serverParameters.getHeaders());

            if (serverParameters.getTimeout() != null) {
                builder.timeout(serverParameters.getTimeout());
            }
        }

        ModernMcpClientProvider provider = builder.build();

        provider.setAllowedTools(serverParameters.getAllowedTools());
        provider.setDisallowedTools(serverParameters.getDisallowedTools());

        return provider;
    }

    /**
     * 根据 serverParameters 配置加载客户端（仅旧协议）
     *
     * <p>返回的是旧协议客户端，不支持 {@code protocol=modern}：遇到时抛出 {@link IllegalArgumentException}
     * （而不是悄悄按旧协议连接、再以握手失败告终）。新协议请用 {@link #fromModernMcpServer(McpServerParameters)}，
     * 或用 {@link #fromMcpServers(Map)} 同时加载新旧两种协议。</p>
     *
     * @param serverParameters 配置参数
     * @throws IllegalArgumentException 配置为 protocol=modern 时
     */
    public static McpClientProvider fromMcpServer(McpServerParameters serverParameters) throws IOException {
        Assert.notNull(serverParameters, "serverParameters is null");

        if (McpProtocol.isModern(serverParameters.getProtocol())) {
            throw new IllegalArgumentException("The mcp server is configured with protocol=modern, "
                    + "which McpClientProviders.fromMcpServer (legacy McpClientProvider) does not support; "
                    + "use McpClientProviders.fromModernMcpServer(..) or McpClientProviders.fromMcpServers(..) instead");
        }

        String type = serverParameters.getTypeOrTransport();

        if (Utils.isEmpty(type)) {
            //兼容没有 type 配置的情况
            if (Utils.isNotEmpty(serverParameters.getUrl())) {
                throw new IllegalArgumentException("The type or transport  is required");
            } else {
                type = McpChannel.STDIO;
            }
        }


        McpClientProvider.Builder builder = McpClientProvider.builder();

        builder.channel(type);
        builder.description(serverParameters.getDescription());

        if (McpChannel.STDIO.equalsIgnoreCase(type)) {
            builder.command(serverParameters.getCommand());
            builder.args(serverParameters.getArgs());
            builder.env(serverParameters.getEnv());
        } else {
            builder.url(serverParameters.getUrl());
            builder.headers(serverParameters.getEnv());
            builder.headers(serverParameters.getHeaders());

            if (serverParameters.getTimeout() != null) {
                builder.httpTimeout(HttpTimeout.of((int) serverParameters.getTimeout().getSeconds()));
                builder.requestTimeout(serverParameters.getTimeout());
                builder.initializationTimeout(serverParameters.getTimeout());
            }
        }

        McpClientProvider provider = builder.build();

        // 传递 allowedTools / disallowedTools 到 provider
        provider.setAllowedTools(serverParameters.getAllowedTools());
        provider.setDisallowedTools(serverParameters.getDisallowedTools());

        return provider;
    }
}