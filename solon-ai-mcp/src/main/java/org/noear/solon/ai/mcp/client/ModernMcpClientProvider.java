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

import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.SubscriptionEvent;
import io.modelcontextprotocol.modern.client.McpSyncSubscriptionListener;
import io.modelcontextprotocol.modern.client.transport.McpClientTransport;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import io.modelcontextprotocol.modern.client.transport.WebRxModernClientTransport;
import org.noear.snack4.ONode;
import org.noear.solon.Utils;
import org.noear.solon.ai.chat.content.*;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.FunctionPrompt;
import org.noear.solon.ai.chat.prompt.FunctionPromptDesc;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.resource.FunctionResource;
import org.noear.solon.ai.chat.resource.FunctionResourceDesc;
import org.noear.solon.ai.chat.resource.ResourcePack;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.FunctionToolDesc;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.mcp.McpChannel;
import org.noear.solon.ai.mcp.McpProtocol;
import org.noear.solon.core.util.RunUtil;
import org.noear.solon.net.http.HttpUtilsBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 新协议（MCP 2026-07-28，modern）客户端（内部实现，由 {@link McpClientProvider} 按协议委托）
 *
 * <ul>
 *     <li>构建时不发生任何网络请求（新协议没有 initialize 握手），也就不需要心跳与重连</li>
 *     <li>服务端要用户输入时（elicitation），由客户端处理器回答后自动重发同一请求（多轮往返）</li>
 *     <li>变更通知走 subscriptions/listen（{@link McpClientProperties#setListen(boolean)}）</li>
 *     <li>不支持 sampling、roots、logging（新规范已弃用）</li>
 * </ul>
 *
 * @author noear
 * @since 4.3
 */
class ModernMcpClientProvider implements McpProvider {
    private static final Logger log = LoggerFactory.getLogger(ModernMcpClientProvider.class);

    private static final String cache_tools = "tools";
    private static final String cache_resources = "resources";
    private static final String cache_resource_templates = "resourceTemplates";
    private static final String cache_prompts = "prompts";

    private final AtomicBoolean isEnabled = new AtomicBoolean(true);
    private final AtomicBoolean isClosed = new AtomicBoolean(false);

    private final McpClientProperties clientProps;
    private final McpClientTransport transport;
    private final McpSyncClient client;
    private McpSyncClient.Listening listening;
    // 最近一次 server/discover 的结果（服务说明只取一次，避免每次渲染都发请求）
    private volatile McpSchema.DiscoverResult lastDiscover;

    private final Map<String, CacheItem> cache = new ConcurrentHashMap<>();

    // 允许工具（空表示全部）
    private Set<String> allowedTools = new HashSet<>();
    // 禁用工具（空表示不禁）
    private Set<String> disallowedTools = new HashSet<>();

    ModernMcpClientProvider(McpClientProperties clientProps) {
        if (Utils.isEmpty(clientProps.getChannel())) {
            clientProps.setChannel(McpChannel.STREAMABLE);
        }

        if (McpChannel.SSE.equalsIgnoreCase(clientProps.getChannel())) {
            throw new IllegalArgumentException("The modern protocol does not support the sse channel, use streamable or stdio");
        }

        clientProps.prepare();

        this.clientProps = clientProps;
        this.transport = buildTransport();
        this.client = buildClient();
    }

    /**
     * 按配置开启 subscriptions/listen（由门面在确定使用新协议后调用：自动协商的探测阶段不开，
     * 避免服务端只说旧协议时白发一次监听请求）
     */
    void startListenIfConfigured() {
        if (clientProps.isListen() && listening == null && isClosed.get() == false) {
            openListen();
        }
    }

    /// ///////////////////

    public Set<String> getAllowedTools() {
        return allowedTools;
    }

    public void setAllowedTools(List<String> allowedTools) {
        if (allowedTools != null) {
            this.allowedTools = new HashSet<>(allowedTools);
        }
    }

    public Set<String> getDisallowedTools() {
        return disallowedTools;
    }

    public void setDisallowedTools(List<String> disallowedTools) {
        if (disallowedTools != null) {
            this.disallowedTools = new HashSet<>(disallowedTools);
        }
    }

    @Override
    public boolean isEnabled() {
        return isEnabled.get();
    }

    @Override
    public void setEnabled(Boolean enabled) {
        if (enabled != null) {
            isEnabled.set(enabled);
        }
    }

    /**
     * 服务描述（配置提供；未配置时返回 null）
     */
    public String getDescription() {
        return clientProps.getDescription();
    }

    /// ///////////////////

    private McpClientTransport buildTransport() {
        if (McpChannel.STDIO.equalsIgnoreCase(clientProps.getChannel())) {
            if (clientProps.getCommand() == null) {
                throw new IllegalArgumentException("Command is null!");
            }

            ServerParameters params = ServerParameters.builder(clientProps.getCommand())
                    .args(clientProps.getArgs())
                    .env(clientProps.getEnv())
                    .build();

            return StdioMcpClientTransport.builder(params).start();
        }

        if (Utils.isEmpty(clientProps.getUrl())) {
            throw new IllegalArgumentException("Url is empty!");
        }

        URI url = URI.create(clientProps.getUrl());
        String baseUri = url.getScheme() + "://" + url.getAuthority();
        String endpoint = Utils.isEmpty(url.getRawQuery()) ? url.getRawPath() : url.getRawPath() + "?" + url.getRawQuery();

        if (Utils.isEmpty(endpoint)) {
            throw new IllegalArgumentException("Endpoint is empty!");
        }

        HttpUtilsBuilder webBuilder = new HttpUtilsBuilder();
        webBuilder.baseUri(baseUri);
        webBuilder.factory(clientProps.getHttpFactory());

        for (Map.Entry<String, String> kv : clientProps.getHeaders().entrySet()) {
            webBuilder.headerSet(kv.getKey(), kv.getValue());
        }

        if (clientProps.getHttpTimeout() != null) {
            webBuilder.timeout(clientProps.getHttpTimeout());
        }

        if (clientProps.getHttpProxy() != null) {
            webBuilder.proxy(clientProps.getHttpProxy());
        }

        if (clientProps.getHttpSsl() != null) {
            webBuilder.ssl(clientProps.getHttpSsl());
        }

        WebRxModernClientTransport.Builder transportBuilder = WebRxModernClientTransport.builder(webBuilder)
                .endpoint(endpoint);

        for (WebRxModernClientTransport.RequestCustomizer customizer : clientProps.getRequestCustomizers()) {
            transportBuilder.requestCustomizer(customizer);
        }

        return transportBuilder.build();
    }

    private McpSyncClient buildClient() {
        McpClient.SyncBuilder builder = McpClient.sync(transport)
                .clientInfo(McpSchema.Implementation.builder(clientProps.getName(), clientProps.getVersion()).build())
                .roundTimeout(clientProps.getRequestTimeout());

        if (clientProps.getCallTimeout() != null) {
            builder.callTimeout(clientProps.getCallTimeout());
        }

        if (clientProps.getFormElicitation() != null) {
            builder.formElicitation(clientProps.getFormElicitation());
        }

        if (clientProps.getUrlElicitation() != null) {
            builder.urlElicitation(clientProps.getUrlElicitation());
        }

        if (clientProps.getProgress() != null) {
            builder.progress(clientProps.getProgress());
        }

        if (clientProps.getTransportContextProvider() != null) {
            builder.transportContextProvider(clientProps.getTransportContextProvider());
        }

        if (clientProps.getModernClientCustomizer() != null) {
            clientProps.getModernClientCustomizer().accept(builder);
        }

        return builder.build();
    }

    private void openListen() {
        listening = client.listen()
                .toolsChanged()
                .promptsChanged()
                .resourcesChanged()
                .open(new McpSyncSubscriptionListener() {
                    @Override
                    public void onEvent(SubscriptionEvent event) {
                        onChange(event);
                    }

                    @Override
                    public void onError(Throwable error) {
                        log.warn("Mcp-Client modern listen stream ended with an error: {}", error.getMessage());
                        reopenListenLater();
                    }

                    @Override
                    public void onComplete() {
                        log.debug("Mcp-Client modern listen stream ended");
                        reopenListenLater();
                    }
                });
    }

    private void reopenListenLater() {
        if (isClosed.get()) {
            return;
        }

        RunUtil.delay(() -> {
            if (isClosed.get() == false) {
                try {
                    openListen();
                } catch (Throwable e) {
                    log.warn("Mcp-Client modern listen reopen failed: {}", e.getMessage());
                    reopenListenLater();
                }
            }
        }, clientProps.getListenRetryInterval().toMillis());
    }

    private void onChange(SubscriptionEvent event) {
        if (event instanceof SubscriptionEvent.Subscribed) {
            //之前的变更可能已错过，全部失效
            clearCache();
        } else if (event instanceof SubscriptionEvent.ToolsListChanged) {
            cache.remove(cache_tools);
        } else if (event instanceof SubscriptionEvent.PromptsListChanged) {
            cache.remove(cache_prompts);
        } else if (event instanceof SubscriptionEvent.ResourcesListChanged) {
            cache.remove(cache_resources);
            cache.remove(cache_resource_templates);
        }

        if (clientProps.getChangeListener() != null) {
            try {
                clientProps.getChangeListener().accept(event);
            } catch (Throwable e) {
                log.warn("Mcp-Client modern change listener failed: {}", e.getMessage(), e);
            }
        }
    }

    /// ///////////////////

    /**
     * 获取 SDK 客户端（可直接使用新协议的全部能力）
     */
    public McpSyncClient getClient() {
        if (isClosed.get()) {
            throw new IllegalStateException("The current status has been closed.");
        }

        return client;
    }

    /**
     * 服务发现（版本、能力、说明；结果按服务端的 ttlMs 缓存）
     */
    public McpSchema.DiscoverResult discover() {
        McpSchema.DiscoverResult result = getClient().discover();
        lastDiscover = result;
        return result;
    }

    /**
     * 实际使用的协议（固定为新协议）
     */
    @Override
    public String getProtocol() {
        return McpProtocol.MODERN;
    }

    /**
     * 服务端描述（新协议的 server/discover 不含 serverInfo，恒为 null）
     */
    @Override
    public String getServerDescription() {
        return null;
    }

    /**
     * 服务端说明（instructions）：只读已取得的 server/discover 结果，不会为此发请求（与旧协议只读握手结果一致；
     * 调用方常在每轮渲染时读取，服务端不可达时每次发请求会拖慢每一轮）。尚未取得时返回 null。
     *
     * <p>结果在协商探测、第一次拉取工具列表（{@link #clearCache()} 之后的第一次同样）或显式调用 {@link #discover()} 时取得。</p>
     */
    @Override
    public String getServerInstructions() {
        McpSchema.DiscoverResult known = lastDiscover;
        return known == null ? null : known.instructions();
    }

    /**
     * 清理缓存（含服务发现结果）
     */
    @Override
    public void clearCache() {
        cache.clear();
        lastDiscover = null;
    }

    @Override
    public void close() {
        if (isClosed.compareAndSet(false, true)) {
            if (listening != null) {
                RunUtil.runAndTry(listening::close);
                listening = null;
            }

            if (transport instanceof StdioMcpClientTransport) {
                RunUtil.runAndTry(((StdioMcpClientTransport) transport)::close);
            }
        }
    }

    /// ///////////////////

    /**
     * 调用工具
     */
    public ToolResult callTool(String name, Map<String, Object> args) {
        return toToolResult(callToolRequest(name, args));
    }

    /**
     * 调用工具（原始结果）
     */
    public McpSchema.CallToolResult callToolRequest(String name, Map<String, Object> args) {
        McpSchema.CallToolResult result = getClient().tool(name).arguments(args).call();

        if (result.isError() != null && result.isError()) {
            log.warn("The tool result is error: {}", result);
        }

        return result;
    }

    private ToolResult callTool(McpSchema.Tool tool, Map<String, Object> args) {
        McpSchema.CallToolResult result = getClient().tool(tool).arguments(args).call();

        if (result.isError() != null && result.isError()) {
            log.warn("The tool result is error: {}", result);
        }

        return toToolResult(result);
    }

    private ToolResult toToolResult(McpSchema.CallToolResult mcpResult) {
        ToolResult result = new ToolResult();
        boolean isError = mcpResult.isError() != null && mcpResult.isError();
        result.setError(isError);

        if (mcpResult.content() != null) {
            for (McpSchema.Content c : mcpResult.content()) {
                ContentBlock block = toBlock(c, isError);
                if (block != null) {
                    result.addBlock(block);
                }
            }
        }

        if (mcpResult.meta() != null) {
            result.metas().putAll(mcpResult.meta());
        }

        return result;
    }

    /**
     * 读取资源
     */
    public ResourcePack readResource(String uri) {
        McpSchema.ReadResourceResult mcpResult = readResourceRequest(uri);
        List<ResourceBlock> resourceList = new ArrayList<>();

        if (mcpResult.contents() != null) {
            for (McpSchema.ResourceContents c : mcpResult.contents()) {
                if (c instanceof McpSchema.TextResourceContents) {
                    McpSchema.TextResourceContents tc = (McpSchema.TextResourceContents) c;

                    TextBlock textBlock = TextBlock.of(tc.text(), tc.mimeType());
                    textBlock.metas().put("url", tc.uri());
                    if (Utils.isNotEmpty(tc.meta())) {
                        textBlock.metas().putAll(tc.meta());
                    }
                    resourceList.add(textBlock);
                } else if (c instanceof McpSchema.BlobResourceContents) {
                    McpSchema.BlobResourceContents bc = (McpSchema.BlobResourceContents) c;

                    BlobBlock blobBlock = BlobBlock.of(bc.blob(), bc.mimeType());
                    blobBlock.metas().put("url", bc.uri());
                    if (Utils.isNotEmpty(bc.meta())) {
                        blobBlock.metas().putAll(bc.meta());
                    }
                    resourceList.add(blobBlock);
                }
            }
        }

        ResourcePack pack = new ResourcePack(resourceList);
        if (Utils.isNotEmpty(mcpResult.meta())) {
            pack.metas().putAll(mcpResult.meta());
        }
        return pack;
    }

    /**
     * 读取资源（原始结果）
     */
    public McpSchema.ReadResourceResult readResourceRequest(String uri) {
        return getClient().resource(uri).read();
    }

    /**
     * 获取提示词
     */
    public Prompt getPrompt(String name, Map<String, Object> args) {
        McpSchema.GetPromptResult mcpResult = getPromptRequest(name, args);
        List<ChatMessage> messages = new ArrayList<>();

        if (Utils.isNotEmpty(mcpResult.messages())) {
            for (McpSchema.PromptMessage pm : mcpResult.messages()) {
                if (pm.role() == McpSchema.Role.ASSISTANT) {
                    if (pm.content() instanceof McpSchema.TextContent) {
                        messages.add(ChatMessage.ofAssistant(((McpSchema.TextContent) pm.content()).text()));
                    }
                } else if (pm.role() == McpSchema.Role.USER) {
                    if (pm.content() instanceof McpSchema.TextContent) {
                        messages.add(ChatMessage.ofUser(((McpSchema.TextContent) pm.content()).text()));
                    } else {
                        ContentBlock block = toBlock(pm.content(), false);
                        if (block != null) {
                            messages.add(ChatMessage.ofUser(block));
                        }
                    }
                }
            }
        }

        Prompt prompt = Prompt.of(messages);
        if (Utils.isNotEmpty(mcpResult.meta())) {
            prompt.attrPut(mcpResult.meta());
        }
        return prompt;
    }

    /**
     * 获取提示词（原始结果）
     */
    public McpSchema.GetPromptResult getPromptRequest(String name, Map<String, Object> args) {
        Map<String, String> stringArgs = new LinkedHashMap<>();
        if (args != null) {
            for (Map.Entry<String, Object> kv : args.entrySet()) {
                if (kv.getValue() != null) {
                    stringArgs.put(kv.getKey(), String.valueOf(kv.getValue()));
                }
            }
        }

        return getClient().prompt(name).arguments(stringArgs).get();
    }

    /// ///////////////////

    /**
     * 获取可用的函数工具（白名单、黑名单过滤后）
     */
    public Collection<FunctionTool> getToolsActivated() {
        return getTools().stream()
                .filter(t -> allowedTools.isEmpty() || allowedTools.contains(t.name()))
                .filter(t -> disallowedTools.isEmpty() || !disallowedTools.contains(t.name()))
                .collect(Collectors.toList());
    }

    @Override
    public Collection<FunctionTool> getTools() {
        return getByCache(cache_tools, this::getToolsDo);
    }

    private Collection<FunctionTool> getToolsDo() {
        List<FunctionTool> toolList = new ArrayList<>();

        //读取全部分页（SDK 会按服务端 ttlMs 保留列表）
        McpSchema.ListToolsResult result = getClient().listTools().list();

        //顺带取一次服务信息（新协议没有握手；与旧协议在第一次连接时取得握手信息对应），失败不影响工具列表
        if (lastDiscover == null) {
            try {
                discover();
            } catch (Throwable e) {
                log.debug("Mcp-Client modern discover failed: {}", e.getMessage());
            }
        }

        for (McpSchema.Tool tool : result.tools()) {
            boolean returnDirect = tool.meta() != null && Boolean.TRUE.equals(tool.meta().get("returnDirect"));

            FunctionToolDesc functionDesc = new FunctionToolDesc(tool.name());
            functionDesc.title(tool.title());
            functionDesc.description(tool.description());
            functionDesc.returnDirect(returnDirect);
            functionDesc.inputSchema(ONode.serialize(tool.inputSchema()));
            functionDesc.outputSchema(tool.outputSchema() == null ? null : ONode.serialize(tool.outputSchema()));
            functionDesc.doHandle((args) -> callTool(tool, args));

            if (Utils.isNotEmpty(tool.meta())) {
                functionDesc.meta().putAll(tool.meta());
            }

            toolList.add(functionDesc);
        }

        return toolList;
    }

    @Override
    public Collection<FunctionResource> getResources() {
        return getByCache(cache_resources, this::getResourcesDo);
    }

    private Collection<FunctionResource> getResourcesDo() {
        List<FunctionResource> resourceList = new ArrayList<>();

        String cursor = null;
        do {
            McpSchema.ListResourcesResult result = getClient().resources().cursor(cursor).list();

            for (McpSchema.Resource resource : result.resources()) {
                FunctionResourceDesc functionDesc = new FunctionResourceDesc(resource.name());
                functionDesc.description(resource.description());
                functionDesc.uri(resource.uri());
                functionDesc.mimeType(resource.mimeType());
                functionDesc.doHandle(this::readResource);

                if (Utils.isNotEmpty(resource.meta())) {
                    functionDesc.meta().putAll(resource.meta());
                }

                resourceList.add(functionDesc);
            }

            cursor = result.nextCursor();
        } while (cursor != null);

        return resourceList;
    }

    /**
     * 获取资源模板
     */
    public Collection<FunctionResource> getResourceTemplates() {
        return getByCache(cache_resource_templates, this::getResourceTemplatesDo);
    }

    private Collection<FunctionResource> getResourceTemplatesDo() {
        List<FunctionResource> resourceList = new ArrayList<>();

        String cursor = null;
        do {
            McpSchema.ListResourceTemplatesResult result = getClient().resourceTemplates().cursor(cursor).list();

            for (McpSchema.ResourceTemplate resource : result.resourceTemplates()) {
                FunctionResourceDesc functionDesc = new FunctionResourceDesc(resource.name());
                functionDesc.description(resource.description());
                functionDesc.uri(resource.uriTemplate());
                functionDesc.mimeType(resource.mimeType());
                functionDesc.doHandle(this::readResource);

                if (Utils.isNotEmpty(resource.meta())) {
                    functionDesc.meta().putAll(resource.meta());
                }

                resourceList.add(functionDesc);
            }

            cursor = result.nextCursor();
        } while (cursor != null);

        return resourceList;
    }

    @Override
    public Collection<FunctionPrompt> getPrompts() {
        return getByCache(cache_prompts, this::getPromptsDo);
    }

    private Collection<FunctionPrompt> getPromptsDo() {
        List<FunctionPrompt> promptList = new ArrayList<>();

        String cursor = null;
        do {
            McpSchema.ListPromptsResult result = getClient().prompts().cursor(cursor).list();

            for (McpSchema.Prompt prompt : result.prompts()) {
                String name = prompt.name();

                FunctionPromptDesc functionDesc = new FunctionPromptDesc(name);
                functionDesc.description(prompt.description());
                if (prompt.arguments() != null) {
                    for (McpSchema.PromptArgument p1 : prompt.arguments()) {
                        functionDesc.paramAdd(p1.name(), Boolean.TRUE.equals(p1.required()), p1.description());
                    }
                }

                functionDesc.doHandle((args) -> getPrompt(name, args));

                if (Utils.isNotEmpty(prompt.meta())) {
                    functionDesc.meta().putAll(prompt.meta());
                }

                promptList.add(functionDesc);
            }

            cursor = result.nextCursor();
        } while (cursor != null);

        return promptList;
    }

    /// ///////////////////

    @SuppressWarnings("unchecked")
    private <T> T getByCache(String key, Supplier<T> supplier) {
        int seconds = clientProps.getCacheSeconds();
        if (seconds <= 0) {
            return supplier.get();
        }

        CacheItem item = cache.get(key);
        long now = System.currentTimeMillis();
        if (item != null && item.expireAt > now) {
            return (T) item.value;
        }

        T value = supplier.get();
        cache.put(key, new CacheItem(value, now + seconds * 1000L));
        return value;
    }

    private static ContentBlock toBlock(McpSchema.Content content, boolean error) {
        if (content instanceof McpSchema.TextContent) {
            String text = ((McpSchema.TextContent) content).text();
            if (error && text.startsWith("Error: ") == false) {
                text = "Error: " + text;
            }
            return TextBlock.of(text);
        } else if (content instanceof McpSchema.ImageContent) {
            McpSchema.ImageContent image = (McpSchema.ImageContent) content;
            if (image.data().contains("://")) {
                return ImageBlock.ofUrl(image.data());
            } else {
                return ImageBlock.ofBase64(image.data(), image.mimeType());
            }
        } else if (content instanceof McpSchema.AudioContent) {
            McpSchema.AudioContent audio = (McpSchema.AudioContent) content;
            if (audio.data().contains("://")) {
                return AudioBlock.ofUrl(audio.data());
            } else {
                return AudioBlock.ofBase64(audio.data(), audio.mimeType());
            }
        }

        return null;
    }

    private static class CacheItem {
        final Object value;
        final long expireAt;

        CacheItem(Object value, long expireAt) {
            this.value = value;
            this.expireAt = expireAt;
        }
    }
}
