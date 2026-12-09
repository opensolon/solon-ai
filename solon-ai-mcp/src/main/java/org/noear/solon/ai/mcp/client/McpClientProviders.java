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
 * <p>每个服务都是 {@link McpClientProvider}（协议协商门面）：{@code protocol} 不填即自动协商
 * （先探测新协议 2026-07-28，不支持时回退旧协议），也可显式写 {@code legacy} / {@code modern}。</p>
 *
 * @author noear
 * @since 3.3
 */
public class McpClientProviders implements ToolProvider, ResourceProvider, PromptProvider, Closeable {
    private final Map<String, McpClientProvider> providers;

    public McpClientProviders(Map<String, McpClientProvider> providers) {
        this.providers = providers;
    }

    /**
     * 获取所有提供者
     */
    public Map<String, McpClientProvider> getProviders() {
        return Collections.unmodifiableMap(providers);
    }

    /**
     * 获取提供者
     *
     * @param key 服务名
     */
    public McpClientProvider getProvider(String key) {
        return providers.get(key);
    }

    /**
     * 数量
     */
    public int size() {
        return providers.size();
    }

    /**
     * 关闭
     */
    @Override
    public void close() throws IOException {
        for (McpClientProvider provider : providers.values()) {
            provider.close();
        }
    }

    /**
     * 获取工具
     */
    @Override
    public Collection<FunctionTool> getTools() {
        List<FunctionTool> tools = new ArrayList<>();
        for (McpClientProvider provider : providers.values()) {
            tools.addAll(provider.getTools());
        }
        return tools;
    }

    /**
     * 获取提示语
     */
    @Override
    public Collection<FunctionPrompt> getPrompts() {
        List<FunctionPrompt> prompts = new ArrayList<>();
        for (McpClientProvider provider : providers.values()) {
            prompts.addAll(provider.getPrompts());
        }
        return prompts;
    }

    /**
     * 获取资源
     */
    @Override
    public Collection<FunctionResource> getResources() {
        List<FunctionResource> resources = new ArrayList<>();
        for (McpClientProvider provider : providers.values()) {
            resources.addAll(provider.getResources());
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
     * 根据 mcpServers 配置加载客户端（只加载启用的）
     *
     * @param mcpServers 配置集合
     */
    public static McpClientProviders fromMcpServers(Map<String, McpServerParameters> mcpServers) throws IOException {
        Map<String, McpClientProvider> mcpClients = new HashMap<>();

        if (Utils.isNotEmpty(mcpServers)) {
            for (Map.Entry<String, McpServerParameters> kv : mcpServers.entrySet()) {
                if (kv.getValue().isEnabled()) {
                    mcpClients.put(kv.getKey(), fromMcpServer(kv.getValue()));
                }
            }
        }

        return new McpClientProviders(mcpClients);
    }

    /**
     * 根据 serverParameters 配置创建客户端（按 protocol 选择；不填即自动协商）
     *
     * <p>构建本身不发生网络请求（显式 legacy 时与旧版一样启动心跳），自动协商在第一次使用时进行。</p>
     *
     * @param serverParameters 配置参数
     * @throws IllegalArgumentException protocol 取值无法识别、modern 搭配 sse 通道、缺少 command / url 时
     */
    public static McpClientProvider fromMcpServer(McpServerParameters serverParameters) throws IOException {
        Assert.notNull(serverParameters, "serverParameters is null");

        //通道：不填时按有无 url 推断（此前有 url 却不填 type 会报错，现在按 streamable 处理）
        String channel = serverParameters.getTypeOrTransport();
        if (Utils.isEmpty(channel)) {
            channel = Utils.isNotEmpty(serverParameters.getUrl()) ? McpChannel.STREAMABLE : McpChannel.STDIO;
        }

        McpClientProperties props = new McpClientProperties();
        props.setChannel(channel);
        props.setProtocol(serverParameters.getProtocol());
        props.setDescription(serverParameters.getDescription());

        if (McpChannel.STDIO.equalsIgnoreCase(channel)) {
            if (serverParameters.getCommand() != null) {
                props.setCommand(serverParameters.getCommand());
            }
            if (serverParameters.getArgs() != null) {
                props.setArgs(new ArrayList<>(serverParameters.getArgs()));
            }
            if (Utils.isNotEmpty(serverParameters.getEnv())) {
                props.getEnv().putAll(serverParameters.getEnv());
            }
        } else {
            props.setUrl(serverParameters.getUrl());
            //远程服务：env 兼作请求头（历史兼容）
            if (Utils.isNotEmpty(serverParameters.getEnv())) {
                props.getHeaders().putAll(serverParameters.getEnv());
            }
            if (Utils.isNotEmpty(serverParameters.getHeaders())) {
                props.getHeaders().putAll(serverParameters.getHeaders());
            }
        }

        //超时对两种通道都生效（stdio 的冷启动，如 npx 首次下载，常超过缺省值）
        if (serverParameters.getTimeout() != null) {
            props.setTimeout(serverParameters.getTimeout());
            props.setHttpTimeout(HttpTimeout.of((int) serverParameters.getTimeout().getSeconds()));
            props.setRequestTimeout(serverParameters.getTimeout());
            props.setInitializationTimeout(serverParameters.getTimeout());
        }

        McpClientProvider provider = new McpClientProvider(props);

        // 传递 allowedTools / disallowedTools 到 provider
        provider.setAllowedTools(serverParameters.getAllowedTools());
        provider.setDisallowedTools(serverParameters.getDisallowedTools());

        return provider;
    }
}
