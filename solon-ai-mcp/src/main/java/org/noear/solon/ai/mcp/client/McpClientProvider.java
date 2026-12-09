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

import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.McpSchema.DiscoverResult;
import io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest;
import io.modelcontextprotocol.modern.McpSchema.ElicitUrlRequest;
import io.modelcontextprotocol.modern.McpSchema.ProgressParams;
import io.modelcontextprotocol.modern.client.McpClient.SyncBuilder;
import io.modelcontextprotocol.modern.client.McpSyncElicitationHandler;
import io.modelcontextprotocol.modern.client.SubscriptionEvent;
import io.modelcontextprotocol.modern.client.transport.WebRxModernClientTransport.RequestCustomizer;
import io.modelcontextprotocol.spec.McpSchema;
import org.noear.solon.Utils;
import org.noear.solon.ai.chat.prompt.FunctionPrompt;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.resource.FunctionResource;
import org.noear.solon.ai.chat.resource.ResourcePack;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.mcp.McpChannel;
import org.noear.solon.ai.mcp.McpProtocol;
import org.noear.solon.core.Props;
import org.noear.solon.core.util.Assert;
import org.noear.solon.lang.Nullable;
import org.noear.solon.net.http.HttpSslSupplier;
import org.noear.solon.net.http.HttpTimeout;
import org.noear.solon.net.http.HttpUtilsFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.modelcontextprotocol.modern.McpSchema.LATEST_PROTOCOL_VERSION;

/**
 * Mcp 客户端提供者（MCP 客户端的唯一入口；新旧协议的差异由它内部处理）
 *
 * <p>按 {@code protocol} 选择协议，不填即自动协商（与 opencode、ZCode 及官方 TypeScript SDK 的 {@code auto} 一致）：</p>
 * <ul>
 *     <li>{@code auto}（缺省）：第一次使用时用新协议的 {@code server/discover} 探测（限时 min(5 秒, timeout / 2)），
 *         服务端声明支持 2026-07-28 就用新协议；超时、HTTP 错误、JSON-RPC 错误、连接被关闭都回退旧协议并完成握手。
 *         stdio 探测成功时沿用探测进程，回退时先回收探测进程再拉起服务进程；探测期间被关闭不再拉起。
 *         两种协议都连不上时原样抛出旧协议的异常（探测失败的原因用 {@link McpProtocolProbeException#findIn} 取），
 *         不记住结果，下次使用重新协商；</li>
 *     <li>{@code legacy}：旧协议（2025-11-25 及更早）；sse 通道一律为旧协议；</li>
 *     <li>{@code modern}：新协议（2026-07-28）。</li>
 * </ul>
 *
 * <pre>{@code
 * McpClientProvider mcpClient = McpClientProvider.builder()
 *         .url("http://localhost:8080/mcp")     //不填 channel：有 url 为 streamable，否则 stdio
 *         .build();                             //不填 protocol：自动协商
 *
 * ChatModel chatModel = ChatModel.of(...)
 *         .defaultToolsAdd(mcpClient)
 *         .build();
 * }</pre>
 *
 * <p>构建不发生网络请求（显式 legacy 时与旧版一样启动心跳）。实际使用的协议用 {@link #getProtocol()} 查看。
 * 新协议专属选项（elicitation、listen、callTimeout 等）与其它选项写在一起，只在实际使用新协议时生效；
 * 旧协议专属选项（心跳、变更消费者等）同理。新协议的服务发现结果用 {@link #discover()} 取。
 * 旧协议专属能力（{@link #getClient()}、{@link #executeWithRetry}、分页列表等）在实际使用旧协议时可用，
 * 使用新协议时抛出 {@link UnsupportedOperationException}。</p>
 *
 * @author noear
 * @since 3.1（4.3 起内部按协议委托新旧两种实现，并支持自动协商）
 */
public class McpClientProvider implements McpProvider {
    private static final Logger log = LoggerFactory.getLogger(McpClientProvider.class);

    /**
     * 新协议探测限时的上限（与 opencode、ZCode 一致）
     */
    public static final Duration PROBE_TIMEOUT_MAX = Duration.ofSeconds(5);

    private static final ExecutorService PROBE_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "mcp-protocol-probe");
        thread.setDaemon(true);
        return thread;
    });

    private final McpClientProperties clientProps;
    private final String protocol;
    private final Duration probeTimeout;

    private final ReentrantLock lock = new ReentrantLock();
    private final AtomicBoolean isEnabled = new AtomicBoolean(true);
    private final AtomicBoolean isClosed = new AtomicBoolean(false);
    private volatile McpProvider delegate;

    private volatile Set<String> allowedTools = new HashSet<>();
    private volatile Set<String> disallowedTools = new HashSet<>();

    /**
     * 用于支持注入
     */
    public McpClientProvider(Properties clientProps) {
        this(Props.from(clientProps).bindTo(new McpClientProperties()));
    }

    /**
     * 用于简单构建（streamable，自动协商）
     */
    public McpClientProvider(String url) {
        this(new McpClientProperties().then(p -> p.setUrl(url)));
    }

    public McpClientProvider(McpClientProperties clientProps) {
        Assert.notNull(clientProps, "clientProps is null");

        //通道：不填时按有无 url 推断
        if (Utils.isEmpty(clientProps.getChannel())) {
            clientProps.setChannel(Utils.isNotEmpty(clientProps.getUrl()) ? McpChannel.STREAMABLE : McpChannel.STDIO);
        }

        String channel = clientProps.getChannel();
        if (McpChannel.STDIO.equalsIgnoreCase(channel)) {
            if (clientProps.getCommand() == null) {
                throw new IllegalArgumentException("Command is null!");
            }
        } else if (Utils.isEmpty(clientProps.getUrl())) {
            throw new IllegalArgumentException("Url is empty!");
        }

        String configured = clientProps.getProtocol();
        if (McpProtocol.isValid(configured) == false) {
            throw new IllegalArgumentException("Unsupported mcp protocol: " + configured + " (legacy, modern or auto)");
        }

        if (McpProtocol.isModern(configured)) {
            if (McpChannel.SSE.equalsIgnoreCase(channel)) {
                throw new IllegalArgumentException("The modern protocol does not support the sse channel, use streamable or stdio");
            }
            this.protocol = McpProtocol.MODERN;
        } else if (McpProtocol.isLegacy(configured) || McpChannel.SSE.equalsIgnoreCase(channel)) {
            //新协议不支持 sse：自动协商没有意义，直接用旧协议
            this.protocol = McpProtocol.LEGACY;
        } else {
            this.protocol = McpProtocol.AUTO;
        }

        this.clientProps = clientProps;
        this.probeTimeout = resolveProbeTimeout(clientProps);

        //确定协议的：与旧版一样在构建时创建（旧协议会启动心跳；新协议没有握手，不发生网络请求）
        if (McpProtocol.LEGACY.equals(protocol)) {
            this.delegate = createLegacy();
        } else if (McpProtocol.MODERN.equals(protocol)) {
            this.delegate = adopt(createModern());
        }
    }

    private static Duration resolveProbeTimeout(McpClientProperties props) {
        if (props.getProbeTimeout() != null) {
            return props.getProbeTimeout();
        }

        Duration timeout = props.getTimeout() == null ? Duration.ofSeconds(30) : props.getTimeout();
        Duration half = timeout.dividedBy(2);
        if (half.isZero() || half.isNegative()) {
            half = Duration.ofMillis(1);
        }
        return half.compareTo(PROBE_TIMEOUT_MAX) < 0 ? half : PROBE_TIMEOUT_MAX;
    }

    // ==================== 协商 ====================

    /**
     * 配置的协议（legacy、modern 或 auto；sse 通道为 legacy）
     */
    public String getProtocolMode() {
        return protocol;
    }

    /**
     * 新协议探测限时（自动协商时有效）
     */
    public Duration getProbeTimeout() {
        return probeTimeout;
    }

    /**
     * 实际客户端（自动协商尚未完成或协商失败时为 null；内部与测试用）
     */
    @Nullable
    McpProvider getDelegate() {
        return delegate;
    }

    /**
     * 完成协商并返回实际客户端（已完成时直接返回）
     *
     * @throws IllegalStateException 已关闭
     * @throws RuntimeException      两种协议都连不上（旧协议的异常；探测失败的原因用 {@link McpProtocolProbeException#findIn} 取）
     */
    McpProvider resolve() {
        McpProvider current = delegate;
        if (current != null) {
            return current;
        }

        lock.lock();
        try {
            if (isClosed.get()) {
                throw new IllegalStateException("The current status has been closed.");
            }

            if (delegate == null) {
                McpProvider resolved = negotiate();
                delegate = adopt(resolved);

                //协商期间被关闭（close 不等协商完成）：收尾并报告已关闭
                if (isClosed.get()) {
                    closeQuietly(resolved);
                    throw new IllegalStateException("The current status has been closed.");
                }
            }

            return delegate;
        } finally {
            lock.unlock();
        }
    }

    private McpProvider negotiate() {
        Throwable probeError;

        ModernMcpClientProvider modern = null;
        try {
            modern = createModern();
            DiscoverResult result = probe(modern);

            List<String> versions = result.supportedVersions();
            if (versions != null && versions.contains(LATEST_PROTOCOL_VERSION)) {
                log.info("Mcp-Client auto negotiated: modern, server supports {}", versions);
                return modern;
            }

            probeError = new IllegalStateException("server supports " + versions + ", not " + LATEST_PROTOCOL_VERSION);
        } catch (Throwable e) {
            probeError = unwrap(e);
        }

        //先回收探测连接（stdio 会等探测进程退出），再拉起旧协议的服务进程
        closeQuietly(modern);

        if (isClosed.get()) {
            //探测期间被关闭：不再拉起服务进程
            throw new IllegalStateException("The current status has been closed.");
        }

        log.debug("Mcp-Client auto: modern probe failed ({}), falling back to legacy", describe(probeError));

        LegacyMcpClientProvider legacy = null;
        try {
            legacy = createLegacy();
            //握手：成功才算协商完成
            legacy.getClient();
            log.info("Mcp-Client auto negotiated: legacy (modern probe: {})", describe(probeError));
            return legacy;
        } catch (Throwable e) {
            closeQuietly(legacy);
            //原样抛出旧协议的异常（类型与 cause 链不变，按异常判断 401 等情形的调用方不受影响），
            //探测失败的原因包成 McpProtocolProbeException 挂在 suppressed 上
            e.addSuppressed(new McpProtocolProbeException("modern probe failed: " + describe(probeError), probeError));
            log.warn("Mcp-Client auto: not reachable with either protocol: modern probe: {}; legacy: {}",
                    describe(probeError), describe(unwrap(e)));
            if (e instanceof RuntimeException) {
                throw (RuntimeException) e;
            }
            if (e instanceof Error) {
                throw (Error) e;
            }
            throw new IllegalStateException(e);
        }
    }

    /**
     * 新协议探测：限时发一次 server/discover
     */
    private DiscoverResult probe(ModernMcpClientProvider modern) throws Exception {
        Future<DiscoverResult> future = PROBE_EXECUTOR.submit(modern::discover);
        try {
            return future.get(probeTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new TimeoutException("server/discover timed out after " + probeTimeout.toMillis() + "ms");
        }
    }

    private ModernMcpClientProvider createModern() {
        return new ModernMcpClientProvider(clientProps);
    }

    /**
     * 启用实际客户端：带上门面上的启用状态与黑白名单；新协议按配置开启监听（探测阶段不开）
     */
    private McpProvider adopt(McpProvider provider) {
        provider.setEnabled(isEnabled.get());
        provider.setAllowedTools(new ArrayList<>(allowedTools));
        provider.setDisallowedTools(new ArrayList<>(disallowedTools));
        if (provider instanceof ModernMcpClientProvider) {
            ((ModernMcpClientProvider) provider).startListenIfConfigured();
        }
        return provider;
    }

    private LegacyMcpClientProvider createLegacy() {
        return new LegacyMcpClientProvider(clientProps);
    }

    /**
     * 旧协议客户端（实际说旧协议时；说新协议时抛出）
     */
    private LegacyMcpClientProvider legacy(String feature) {
        McpProvider current = resolve();
        if (current instanceof LegacyMcpClientProvider) {
            return (LegacyMcpClientProvider) current;
        }

        throw new UnsupportedOperationException(feature + " is only available with the legacy protocol, "
                + "but the server speaks " + current.getProtocol());
    }

    private static Throwable unwrap(Throwable e) {
        Throwable cur = e;
        while ((cur instanceof ExecutionException || cur instanceof CompletionException) && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    private static String describe(Throwable e) {
        if (e == null) {
            return "unknown";
        }
        String message = e.getMessage();
        return Utils.isEmpty(message) ? e.getClass().getSimpleName() : message;
    }

    private static void closeQuietly(McpProvider provider) {
        if (provider != null) {
            try {
                provider.close();
            } catch (Throwable e) {
                log.debug("Mcp-Client close failed: {}", e.getMessage());
            }
        }
    }

    // ==================== McpProvider ====================

    /**
     * 实际使用的协议（legacy 或 modern；自动协商尚未完成时为 null）
     */
    @Override
    public String getProtocol() {
        McpProvider current = delegate;
        return current == null ? null : current.getProtocol();
    }

    @Override
    public String getDescription() {
        return clientProps.getDescription();
    }

    /**
     * 服务端在旧协议握手时上报的实现信息（不会为此建立连接；新协议、尚未连接时返回 null）
     */
    public McpSchema.Implementation getServerInfo() {
        McpProvider current = delegate;
        return current instanceof LegacyMcpClientProvider ? ((LegacyMcpClientProvider) current).getServerInfo() : null;
    }

    @Override
    public String getServerDescription() {
        McpSchema.Implementation info = getServerInfo();
        return info == null ? null : info.description();
    }

    /**
     * 服务端上报的使用说明（只读已知结果，不会为此建立连接或发请求；尚未协商、尚未取得时返回 null）。
     * 旧协议取握手结果，新协议取 server/discover 的结果（协商探测或第一次拉取工具列表时取得）。
     */
    @Override
    public String getServerInstructions() {
        McpProvider current = delegate;
        return current == null ? null : current.getServerInstructions();
    }

    /**
     * 新协议的服务发现（server/discover：支持的版本、能力、说明）
     *
     * <p>会完成协商；实际使用旧协议时返回 null。</p>
     *
     * @since 4.3
     */
    @Nullable
    public DiscoverResult discover() {
        McpProvider current = resolve();
        if (current instanceof ModernMcpClientProvider) {
            return ((ModernMcpClientProvider) current).discover();
        }
        return null;
    }

    @Override
    public boolean isEnabled() {
        return isEnabled.get();
    }

    @Override
    public void setEnabled(Boolean enabled) {
        if (enabled != null) {
            isEnabled.set(enabled);
            McpProvider current = delegate;
            if (current != null) {
                current.setEnabled(enabled);
            }
        }
    }

    @Override
    public Set<String> getAllowedTools() {
        return allowedTools;
    }

    @Override
    public void setAllowedTools(List<String> allowedTools) {
        if (allowedTools != null) {
            this.allowedTools = new HashSet<>(allowedTools);
            McpProvider current = delegate;
            if (current != null) {
                current.setAllowedTools(allowedTools);
            }
        }
    }

    @Override
    public Set<String> getDisallowedTools() {
        return disallowedTools;
    }

    @Override
    public void setDisallowedTools(List<String> disallowedTools) {
        if (disallowedTools != null) {
            this.disallowedTools = new HashSet<>(disallowedTools);
            McpProvider current = delegate;
            if (current != null) {
                current.setDisallowedTools(disallowedTools);
            }
        }
    }

    @Override
    public Collection<FunctionTool> getTools() {
        return resolve().getTools();
    }

    @Override
    public Collection<FunctionTool> getToolsActivated() {
        return resolve().getToolsActivated();
    }

    @Override
    public Collection<FunctionResource> getResources() {
        return resolve().getResources();
    }

    @Override
    public Collection<FunctionResource> getResourceTemplates() {
        return resolve().getResourceTemplates();
    }

    @Override
    public Collection<FunctionPrompt> getPrompts() {
        return resolve().getPrompts();
    }

    @Override
    public ToolResult callTool(String name, Map<String, Object> args) {
        return resolve().callTool(name, args);
    }

    @Override
    public ResourcePack readResource(String uri) {
        return resolve().readResource(uri);
    }

    @Override
    public Prompt getPrompt(String name, Map<String, Object> args) {
        return resolve().getPrompt(name, args);
    }

    @Override
    public void clearCache() {
        McpProvider current = delegate;
        if (current != null) {
            current.clearCache();
        }
    }

    /**
     * 关闭（不等待进行中的协商：协商完成后发现已关闭会自行释放连接）
     */
    @Override
    public void close() {
        if (isClosed.compareAndSet(false, true)) {
            closeQuietly(delegate);
        }
    }

    // ==================== 旧协议专属（实际说旧协议时转发） ====================

    /**
     * 旧协议客户端（会建立连接）
     */
    public McpAsyncClient getClient() {
        return legacy("getClient").getClient();
    }

    public <T> T executeWithRetry(Function<McpAsyncClient, Mono<T>> action) {
        return legacy("executeWithRetry").executeWithRetry(action);
    }

    public void setLoggingLevel(McpSchema.LoggingLevel loggingLevel) {
        legacy("setLoggingLevel").setLoggingLevel(loggingLevel);
    }

    /**
     * 重新打开（{@link #close()} 之后可再用；未关闭时不做任何事）
     *
     * <p>显式旧协议：与旧版一样重新连接；显式新协议：重新创建客户端（没有握手，不发生网络请求）；
     * 自动协商：下次使用时重新协商（服务端在此期间换了协议也能用上）。</p>
     */
    public void reopen() {
        lock.lock();
        try {
            if (isClosed.get() == false) {
                return;
            }

            isClosed.set(false);

            McpProvider current = delegate;
            if (McpProtocol.LEGACY.equals(protocol) && current instanceof LegacyMcpClientProvider) {
                ((LegacyMcpClientProvider) current).reopen();
            } else if (McpProtocol.MODERN.equals(protocol)) {
                delegate = adopt(createModern());
            } else {
                delegate = null;
            }
        } finally {
            lock.unlock();
        }
    }

    public McpSchema.CallToolResult callToolRequest(String name, Map<String, Object> args) {
        return legacy("callToolRequest").callToolRequest(name, args);
    }

    public McpSchema.ReadResourceResult readResourceRequest(String uri) {
        return legacy("readResourceRequest").readResourceRequest(uri);
    }

    public McpSchema.GetPromptResult getPromptRequest(String name, Map<String, Object> args) {
        return legacy("getPromptRequest").getPromptRequest(name, args);
    }

    public Collection<FunctionTool> getTools(String cursor) {
        return legacy("getTools(cursor)").getTools(cursor);
    }

    public Collection<FunctionResource> getResources(String cursor) {
        return legacy("getResources(cursor)").getResources(cursor);
    }

    public Collection<FunctionResource> getResourceTemplates(String cursor) {
        return legacy("getResourceTemplates(cursor)").getResourceTemplates(cursor);
    }

    public Collection<FunctionPrompt> getPrompts(String cursor) {
        return legacy("getPrompts(cursor)").getPrompts(cursor);
    }

    @Override
    public String toString() {
        return "McpClientProvider{channel=" + clientProps.getChannel()
                + ", protocolMode=" + protocol + ", protocol=" + getProtocol() + "}";
    }

    /// /////////////////////////////

    /**
     * 根据 mcpServers 配置加载客户端
     *
     * @param uri 配置资源地址
     * @deprecated 3.3 {@link McpClientProviders#fromMcpServers(String)}
     */
    @Deprecated
    public static Map<String, McpClientProvider> fromMcpServers(String uri) throws IOException {
        return McpClientProviders.fromMcpServers(uri).getProviders();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private final McpClientProperties props = new McpClientProperties();

        // for protocol

        /**
         * 协议：legacy、modern 或 auto（缺省 auto：先探测新协议 2026-07-28，不支持时回退旧协议）
         *
         * @since 4.3
         */
        public Builder protocol(String protocol) {
            props.setProtocol(protocol);
            return this;
        }

        /**
         * 自动协商时新协议探测的限时（缺省 min(5 秒, timeout / 2)）
         *
         * @since 4.3
         */
        public Builder probeTimeout(Duration probeTimeout) {
            props.setProbeTimeout(probeTimeout);
            return this;
        }

        // for mcp

        public Builder name(String name) {
            props.setName(name);
            return this;
        }

        public Builder version(String version) {
            props.setVersion(version);
            return this;
        }

        /**
         * 服务描述（给人和模型看的功能说明）
         *
         * @since 4.2.0
         */
        public Builder description(String description) {
            props.setDescription(description);
            return this;
        }

        public Builder channel(String channel) {
            props.setChannel(channel);
            return this;
        }

        public Builder requestTimeout(Duration requestTimeout) {
            props.setRequestTimeout(requestTimeout);
            return this;
        }

        public Builder initializationTimeout(Duration initializationTimeout) {
            props.setInitializationTimeout(initializationTimeout);
            return this;
        }

        /**
         * 心跳间隔（旧协议）
         */
        public Builder heartbeatInterval(Duration heartbeatInterval) {
            props.setHeartbeatInterval(heartbeatInterval);
            return this;
        }

        public Builder cacheSeconds(int cacheSeconds) {
            props.setCacheSeconds(cacheSeconds);
            return this;
        }

        /**
         * 旧协议客户端定制（只在实际使用旧协议时应用）
         */
        public Builder customize(Consumer<McpClient.AsyncSpec> clientCustomizer) {
            props.setClientCustomizer(clientCustomizer);
            return this;
        }

        // for http

        public Builder url(String url) {
            props.setUrl(url);
            return this;
        }

        public Builder header(String name, String value) {
            props.getHeaders().put(name, value);
            return this;
        }

        public Builder headers(Map<String, String> headers) {
            if (Utils.isNotEmpty(headers)) {
                props.getHeaders().putAll(headers);
            }
            return this;
        }

        public Builder timeout(Duration duration) {
            props.setTimeout(duration);
            return this;
        }

        public Builder httpTimeout(HttpTimeout httpTimeout) {
            props.setHttpTimeout(httpTimeout);
            return this;
        }

        public Builder httpProxy(Proxy httpProxy) {
            props.setHttpProxy(httpProxy);
            return this;
        }

        public Builder httpProxy(String host, int port) {
            return httpProxy(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(host, port)));
        }

        public Builder httpSsl(HttpSslSupplier httpSslSupplier) {
            props.setHttpSsl(httpSslSupplier);
            return this;
        }

        public Builder httpFactory(HttpUtilsFactory httpUtilsFactory) {
            props.setHttpFactory(httpUtilsFactory);
            return this;
        }

        //for studio

        public Builder command(String command) {
            Assert.notNull(command, "The command can not be null");
            props.setCommand(command);
            return this;
        }

        public Builder args(String... args) {
            Assert.notNull(args, "The args can not be null");
            props.setArgs(Arrays.asList(args));
            return this;
        }

        public Builder args(List<String> args) {
            Assert.notNull(args, "The args can not be null");
            props.setArgs(new ArrayList<>(args));
            return this;
        }

        public Builder arg(String arg) {
            Assert.notNull(arg, "The arg can not be null");
            props.getArgs().add(arg);
            return this;
        }

        public Builder env(Map<String, String> env) {
            if (Utils.isNotEmpty(env)) {
                props.getEnv().putAll(env);
            }
            return this;
        }

        public Builder addEnvVar(String key, String value) {
            Assert.notNull(key, "The key can not be null");
            Assert.notNull(value, "The value can not be null");
            props.getEnv().put(key, value);
            return this;
        }

        /// ////////////

        /**
         * 工具变更消费者（旧协议）
         */
        public Builder toolsChangeConsumer(Function<List<McpSchema.Tool>, Mono<Void>> toolsChangeConsumer) {
            props.setToolsChangeConsumer(toolsChangeConsumer);
            return this;
        }

        /**
         * 资源变更消费者（旧协议）
         */
        public Builder resourcesChangeConsumer(Function<List<McpSchema.Resource>, Mono<Void>> resourcesChangeConsumer) {
            props.setResourcesChangeConsumer(resourcesChangeConsumer);
            return this;
        }

        /**
         * 资源更新消费者（旧协议）
         */
        public Builder resourcesUpdateConsumer(Function<List<McpSchema.ResourceContents>, Mono<Void>> resourcesUpdateConsumer) {
            props.setResourcesUpdateConsumer(resourcesUpdateConsumer);
            return this;
        }

        /**
         * 提示语变更消费者（旧协议）
         */
        public Builder promptsChangeConsumer(Function<List<McpSchema.Prompt>, Mono<Void>> promptsChangeConsumer) {
            props.setPromptsChangeConsumer(promptsChangeConsumer);
            return this;
        }

        // for modern（新协议专属，只在实际使用新协议时生效）

        /**
         * 一次完整调用的超时（新协议：含多轮往返与等待用户输入；默认不限）
         *
         * @since 4.3
         */
        public Builder callTimeout(Duration callTimeout) {
            props.setCallTimeout(callTimeout);
            return this;
        }

        /**
         * 表单式 elicitation 处理器（新协议：服务端要求用户填写表单时调用，回答后自动重发同一请求）
         *
         * @since 4.3
         */
        public Builder formElicitation(McpSyncElicitationHandler<ElicitFormRequest> handler) {
            props.setFormElicitation(handler);
            return this;
        }

        /**
         * URL 式 elicitation 处理器（新协议：服务端要求用户打开链接时调用）
         *
         * @since 4.3
         */
        public Builder urlElicitation(McpSyncElicitationHandler<ElicitUrlRequest> handler) {
            props.setUrlElicitation(handler);
            return this;
        }

        /**
         * 进度监听（新协议）
         *
         * @since 4.3
         */
        public Builder progress(Consumer<ProgressParams> listener) {
            props.setProgress(listener);
            return this;
        }

        /**
         * 调用身份（传输上下文）提供者（新协议；配合 requestCustomizer 把身份写入请求头）
         *
         * @since 4.3
         */
        public Builder transportContextProvider(Supplier<McpTransportContext> provider) {
            props.setTransportContextProvider(provider);
            return this;
        }

        /**
         * 请求定制器（新协议，仅 http；如按调用身份添加鉴权头）
         *
         * @since 4.3
         */
        public Builder requestCustomizer(RequestCustomizer customizer) {
            props.addRequestCustomizer(customizer);
            return this;
        }

        /**
         * 是否保持 subscriptions/listen 监听（新协议：服务端变更时自动失效本地列表缓存）
         *
         * @since 4.3
         */
        public Builder listen(boolean listen) {
            props.setListen(listen);
            return this;
        }

        /**
         * 变更事件监听（新协议，需 listen=true）
         *
         * @since 4.3
         */
        public Builder changeListener(Consumer<SubscriptionEvent> listener) {
            props.setChangeListener(listener);
            return this;
        }

        /**
         * 新协议 SDK 客户端构建定制（旧协议用 {@link #customize(Consumer)}）
         *
         * @since 4.3
         */
        public Builder modernCustomize(Consumer<SyncBuilder> customizer) {
            props.setModernClientCustomizer(customizer);
            return this;
        }

        public McpClientProvider build() {
            return new McpClientProvider(props);
        }
    }
}
