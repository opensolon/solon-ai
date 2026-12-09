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
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.McpSyncElicitationHandler;
import io.modelcontextprotocol.modern.client.SubscriptionEvent;
import io.modelcontextprotocol.modern.client.McpSyncSubscriptionListener;
import io.modelcontextprotocol.modern.client.transport.McpClientTransport;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import io.modelcontextprotocol.modern.client.transport.WebRxModernClientTransport;
import org.noear.snack4.ONode;
import org.noear.solon.Utils;
import org.noear.solon.ai.AiSwitchable;
import org.noear.solon.ai.chat.content.*;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.FunctionPrompt;
import org.noear.solon.ai.chat.prompt.FunctionPromptDesc;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.prompt.PromptProvider;
import org.noear.solon.ai.chat.resource.FunctionResource;
import org.noear.solon.ai.chat.resource.FunctionResourceDesc;
import org.noear.solon.ai.chat.resource.ResourcePack;
import org.noear.solon.ai.chat.resource.ResourceProvider;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.FunctionToolDesc;
import org.noear.solon.ai.chat.tool.ToolProvider;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.mcp.McpChannel;
import org.noear.solon.ai.mcp.McpProtocol;
import org.noear.solon.core.Props;
import org.noear.solon.core.util.RunUtil;
import org.noear.solon.net.http.HttpUtilsBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 新协议（MCP 2026-07-28，modern）客户端提供者
 *
 * <p>与 {@link LegacyMcpClientProvider}（旧协议）用法一致，可直接作为 ChatModel 的工具源。
 * 不确定服务端说哪一版时用 {@link McpClientProvider}（缺省自动协商）。区别：</p>
 * <ul>
 *     <li>构建时不发生任何网络请求（新协议没有 initialize 握手），也就不需要心跳与重连</li>
 *     <li>服务端要用户输入时（elicitation），由客户端处理器回答后自动重发同一请求（多轮往返）</li>
 *     <li>变更通知走 subscriptions/listen（{@link Builder#listen(boolean)}）</li>
 *     <li>不支持 sampling、roots、logging（新规范已弃用）</li>
 * </ul>
 *
 * <pre>{@code
 * ModernMcpClientProvider mcpClient = ModernMcpClientProvider.builder()
 *         .url("http://localhost:8080/mcp")
 *         .build();
 *
 * ChatModel chatModel = ChatModel.of(...)
 *         .defaultToolAdd(mcpClient)
 *         .build();
 * }</pre>
 *
 * @author noear
 * @since 4.3
 */
public class ModernMcpClientProvider implements McpProvider {
    private static final Logger log = LoggerFactory.getLogger(ModernMcpClientProvider.class);

    private static final String cache_tools = "tools";
    private static final String cache_resources = "resources";
    private static final String cache_resource_templates = "resourceTemplates";
    private static final String cache_prompts = "prompts";

    private final AtomicBoolean isEnabled = new AtomicBoolean(true);
    private final AtomicBoolean isClosed = new AtomicBoolean(false);

    private final McpClientProperties clientProps;
    private final Options options;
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

    /**
     * 用于支持注入
     */
    public ModernMcpClientProvider(Properties clientProps) {
        this(Props.from(clientProps).bindTo(new McpClientProperties()));
    }

    /**
     * 用于简单构建（streamable）
     */
    public ModernMcpClientProvider(String url) {
        this(new McpClientProperties().then(p -> {
            p.setChannel(McpChannel.STREAMABLE);
            p.setUrl(url);
        }));
    }

    public ModernMcpClientProvider(McpClientProperties clientProps) {
        this(clientProps, new Options());
    }

    protected ModernMcpClientProvider(McpClientProperties clientProps, Options options) {
        if (Utils.isEmpty(clientProps.getChannel())) {
            clientProps.setChannel(McpChannel.STREAMABLE);
        }

        if (McpChannel.SSE.equalsIgnoreCase(clientProps.getChannel())) {
            throw new IllegalArgumentException("The modern protocol does not support the sse channel, use streamable or stdio");
        }

        clientProps.prepare();

        this.clientProps = clientProps;
        this.options = options;
        this.transport = buildTransport();
        this.client = buildClient();

        if (options.listen) {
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

        for (WebRxModernClientTransport.RequestCustomizer customizer : options.requestCustomizers) {
            transportBuilder.requestCustomizer(customizer);
        }

        return transportBuilder.build();
    }

    private McpSyncClient buildClient() {
        McpClient.SyncBuilder builder = McpClient.sync(transport)
                .clientInfo(McpSchema.Implementation.builder(clientProps.getName(), clientProps.getVersion()).build())
                .roundTimeout(clientProps.getRequestTimeout());

        if (options.callTimeout != null) {
            builder.callTimeout(options.callTimeout);
        }

        if (options.formElicitation != null) {
            builder.formElicitation(options.formElicitation);
        }

        if (options.urlElicitation != null) {
            builder.urlElicitation(options.urlElicitation);
        }

        if (options.progress != null) {
            builder.progress(options.progress);
        }

        if (options.transportContextProvider != null) {
            builder.transportContextProvider(options.transportContextProvider);
        }

        if (options.clientCustomizer != null) {
            options.clientCustomizer.accept(builder);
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
        }, options.listenRetryInterval.toMillis());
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

        if (options.changeListener != null) {
            try {
                options.changeListener.accept(event);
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
     * 服务端说明（instructions）：取最近一次 server/discover 的结果；尚未取得时发一次请求并记住（失败时返回 null）。
     * {@link #clearCache()} 后下次会重新获取。
     */
    @Override
    public String getServerInstructions() {
        McpSchema.DiscoverResult known = lastDiscover;
        if (known != null) {
            return known.instructions();
        }

        try {
            return discover().instructions();
        } catch (Throwable e) {
            log.debug("Mcp-Client modern discover failed: {}", e.getMessage());
            return null;
        }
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

    /// ///////////////////

    /**
     * 新协议专属选项
     */
    protected static class Options {
        private Duration callTimeout;
        private McpSyncElicitationHandler<McpSchema.ElicitFormRequest> formElicitation;
        private McpSyncElicitationHandler<McpSchema.ElicitUrlRequest> urlElicitation;
        private Consumer<McpSchema.ProgressParams> progress;
        private Supplier<McpTransportContext> transportContextProvider;
        private Consumer<McpClient.SyncBuilder> clientCustomizer;
        private final List<WebRxModernClientTransport.RequestCustomizer> requestCustomizers = new ArrayList<>();
        private boolean listen;
        private Duration listenRetryInterval = Duration.ofSeconds(5);
        private Consumer<SubscriptionEvent> changeListener;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private final McpClientProperties props;
        private final Options options = new Options();

        public Builder() {
            props = new McpClientProperties();
            props.setChannel(McpChannel.STREAMABLE);
        }

        /**
         * 基于已有属性构建（协商门面 {@link McpClientProvider} 用：新旧协议共用同一份连接属性）
         */
        Builder(McpClientProperties props) {
            this.props = props;
        }

        /**
         * 客户端名称（clientInfo）
         */
        public Builder name(String name) {
            props.setName(name);
            return this;
        }

        /**
         * 客户端版本（clientInfo）
         */
        public Builder version(String version) {
            props.setVersion(version);
            return this;
        }

        /**
         * 服务描述（给人和模型看；不参与连接）
         */
        public Builder description(String description) {
            props.setDescription(description);
            return this;
        }

        /**
         * 通道（streamable 或 stdio；默认 streamable）
         */
        public Builder channel(String channel) {
            props.setChannel(channel);
            return this;
        }

        /**
         * 完整地址（如 http://localhost:8080/mcp）
         */
        public Builder url(String url) {
            props.setUrl(url);
            return this;
        }

        public Builder header(String name, String value) {
            props.getHeaders().put(name, value);
            return this;
        }

        public Builder headers(Map<String, String> headers) {
            if (headers != null) {
                props.getHeaders().putAll(headers);
            }
            return this;
        }

        /**
         * 总超时（http 超时与轮次超时的默认值）
         */
        public Builder timeout(Duration timeout) {
            props.setTimeout(timeout);
            return this;
        }

        /**
         * 一次网络往返的超时（默认随 timeout）
         */
        public Builder roundTimeout(Duration roundTimeout) {
            props.setRequestTimeout(roundTimeout);
            return this;
        }

        /**
         * 一次完整调用的超时（含多轮往返与等待用户输入；默认不限）
         */
        public Builder callTimeout(Duration callTimeout) {
            options.callTimeout = callTimeout;
            return this;
        }

        /**
         * 列表缓存秒数（默认 30；0 表示不缓存）
         */
        public Builder cacheSeconds(int cacheSeconds) {
            props.setCacheSeconds(cacheSeconds);
            return this;
        }

        /**
         * http 构建定制（代理、ssl、工厂等可通过 McpClientProperties 配置）
         */
        public Builder props(Consumer<McpClientProperties> customizer) {
            customizer.accept(props);
            return this;
        }

        /**
         * stdio 命令
         */
        public Builder command(String command) {
            props.setCommand(command);
            return this;
        }

        /**
         * stdio 参数
         */
        public Builder args(String... args) {
            props.setArgs(new ArrayList<>(Arrays.asList(args)));
            return this;
        }

        /**
         * stdio 参数
         */
        public Builder args(List<String> args) {
            props.setArgs(args);
            return this;
        }

        /**
         * stdio 环境变量
         */
        public Builder env(Map<String, String> env) {
            props.setEnv(env);
            return this;
        }

        /**
         * 表单式 elicitation 处理器（服务端要求用户填写表单时调用）
         */
        public Builder formElicitation(McpSyncElicitationHandler<McpSchema.ElicitFormRequest> handler) {
            options.formElicitation = handler;
            return this;
        }

        /**
         * URL 式 elicitation 处理器（服务端要求用户打开链接时调用）
         */
        public Builder urlElicitation(McpSyncElicitationHandler<McpSchema.ElicitUrlRequest> handler) {
            options.urlElicitation = handler;
            return this;
        }

        /**
         * 进度监听
         */
        public Builder progress(Consumer<McpSchema.ProgressParams> listener) {
            options.progress = listener;
            return this;
        }

        /**
         * 调用身份（传输上下文）提供者；配合 requestCustomizer 把身份写入请求头
         */
        public Builder transportContextProvider(Supplier<McpTransportContext> provider) {
            options.transportContextProvider = provider;
            return this;
        }

        /**
         * 请求定制器（如添加鉴权头；仅 http）
         */
        public Builder requestCustomizer(WebRxModernClientTransport.RequestCustomizer customizer) {
            options.requestCustomizers.add(customizer);
            return this;
        }

        /**
         * 是否保持 subscriptions/listen 监听（服务端变更时自动失效本地列表缓存）
         */
        public Builder listen(boolean listen) {
            options.listen = listen;
            return this;
        }

        /**
         * 变更事件监听（需 listen=true）
         */
        public Builder changeListener(Consumer<SubscriptionEvent> listener) {
            options.changeListener = listener;
            return this;
        }

        /**
         * SDK 客户端构建定制
         */
        public Builder customize(Consumer<McpClient.SyncBuilder> customizer) {
            options.clientCustomizer = customizer;
            return this;
        }

        public ModernMcpClientProvider build() {
            return new ModernMcpClientProvider(props, options);
        }
    }
}
