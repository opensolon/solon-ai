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
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.server.HmacRequestStateCodec;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.feature.McpChangeFeed;
import io.modelcontextprotocol.modern.server.feature.PromptsFeature;
import io.modelcontextprotocol.modern.server.feature.ResourcesFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.transport.StdioMcpTransport;
import io.modelcontextprotocol.modern.server.transport.WebRxModernServerTransport;
import io.modelcontextprotocol.server.transport.IMcpHttpServerTransport;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityValidator;
import io.modelcontextprotocol.spec.McpSchema;
import org.noear.solon.Solon;
import org.noear.solon.Utils;
import org.noear.solon.ai.chat.prompt.FunctionPrompt;
import org.noear.solon.ai.chat.resource.FunctionResource;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.mcp.McpChannel;
import org.noear.solon.ai.mcp.server.McpServerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.Consumer;

/**
 * 新协议（MCP 2026-07-28，modern）服务宿主
 *
 * <p>无状态、无 initialize 握手。工具、资源、提示词由可变的仓库（注册表）提供，
 * 变更通过 {@code subscriptions/listen} 广播给监听中的客户端。</p>
 *
 * <ul>
 *     <li>channel=streamable（streamable_stateless 视同）：{@link WebRxModernServerTransport}</li>
 *     <li>channel=stdio：SDK 的 {@link StdioMcpTransport}</li>
 * </ul>
 *
 * @author noear
 * @since 4.3
 */
public class ModernMcpServerHost implements McpServerHost {
    private static final Logger log = LoggerFactory.getLogger(ModernMcpServerHost.class);

    private final McpServerProperties serverProperties;
    private final ServerTransportSecurityValidator securityValidator;
    private final String mcpEndpoint;
    private final boolean stdio;

    private final McpChangeFeed changeFeed;
    private final ModernToolRegistry toolRegistry;
    private final ModernResourceRegistry resourceRegistry;
    private final ModernPromptRegistry promptRegistry;

    private final McpServer.Builder serverBuilder;
    private McpServer server;

    private WebRxModernServerTransport httpTransport;
    private StdioMcpTransport stdioTransport;
    private Disposable stdioDisposable;

    public ModernMcpServerHost(McpServerProperties serverProps, ServerTransportSecurityValidator securityValidator) {
        this.serverProperties = serverProps;
        this.securityValidator = securityValidator;
        this.stdio = McpChannel.STDIO.equalsIgnoreCase(serverProps.getChannel());

        if (McpChannel.SSE.equalsIgnoreCase(serverProps.getChannel())) {
            throw new IllegalArgumentException("The modern protocol does not support the sse channel, use streamable or stdio");
        }

        if (stdio) {
            this.mcpEndpoint = null;
        } else if (Utils.isNotEmpty(serverProps.getMcpEndpoint())) {
            this.mcpEndpoint = serverProps.getMcpEndpoint();
        } else if (Utils.isNotEmpty(serverProps.getSseEndpoint())) {
            this.mcpEndpoint = serverProps.getSseEndpoint();
        } else {
            this.mcpEndpoint = "/mcp";
        }

        McpServerProperties.Modern modern = serverProps.getModern();
        if (modern == null) {
            modern = new McpServerProperties.Modern();
            serverProps.setModern(modern);
        }

        this.changeFeed = new McpChangeFeed();
        this.toolRegistry = new ModernToolRegistry(changeFeed);
        this.resourceRegistry = new ModernResourceRegistry(changeFeed, modern.isResourceSubscribe());
        this.promptRegistry = new ModernPromptRegistry(changeFeed);

        long listTtlMs = modern.getListTtl() == null ? 0L : modern.getListTtl().toMillis();
        CacheScope listCacheScope = modern.getListCacheScope() == null ? CacheScope.PRIVATE : modern.getListCacheScope();

        this.serverBuilder = McpServer.builder()
                .serverInfo(Implementation.builder(serverProps.getName(), serverProps.getVersion()).build())
                .feature(ToolsFeature.ofAsync(toolRegistry, McpJsonDefaults.getMapper(), McpJsonDefaults.getSchemaValidator(), listTtlMs, listCacheScope))
                .feature(ResourcesFeature.ofAsync(resourceRegistry, McpJsonDefaults.getMapper(), listTtlMs, listCacheScope))
                .feature(PromptsFeature.ofAsync(promptRegistry, McpJsonDefaults.getMapper(), listTtlMs, listCacheScope));

        if (Utils.isNotEmpty(modern.getSupportedVersions())) {
            serverBuilder.supportedVersions(modern.getSupportedVersions());
        }

        if (modern.getDiscoverTtl() != null) {
            serverBuilder.discoverCache(modern.getDiscoverTtl().toMillis(),
                    modern.getDiscoverCacheScope() == null ? CacheScope.PRIVATE : modern.getDiscoverCacheScope());
        }

        if (modern.isSubscriptions()) {
            serverBuilder.subscriptions(changeFeed);
        }

        if (Utils.isNotEmpty(modern.getRequestStateSecret()) || modern.getRequestStateTtl() != null) {
            HmacRequestStateCodec.Builder codecBuilder = HmacRequestStateCodec.builder().jsonMapper(McpJsonDefaults.getMapper());

            if (Utils.isNotEmpty(modern.getRequestStateSecret())) {
                byte[] key = modern.getRequestStateSecret().getBytes(StandardCharsets.UTF_8);
                if (key.length < 32) {
                    log.warn("Mcp-Server modern requestStateSecret is shorter than 32 bytes, name={}", serverProps.getName());
                }
                codecBuilder.key(key);
            }

            if (modern.getRequestStateTtl() != null) {
                codecBuilder.ttl(modern.getRequestStateTtl());
            }

            serverBuilder.requestStateCodec(codecBuilder.build());
        }
    }

    /**
     * 定制 SDK 服务构建器（在首次 build 前有效；如添加扩展特性、替换 requestState 编解码器等）
     */
    public void customize(Consumer<McpServer.Builder> customizer) {
        if (server != null) {
            throw new IllegalStateException("The modern server has been built");
        }

        customizer.accept(serverBuilder);
    }

    /**
     * 新协议不支持（已弃用）日志通知，忽略
     */
    @Override
    public void setLoggingLevel(McpSchema.LoggingLevel loggingLevel) {
        log.debug("Mcp-Server modern protocol ignores logging level: {}", loggingLevel);
    }

    @Override
    public String getMcpEndpoint() {
        return mcpEndpoint;
    }

    @Override
    public String getMessageEndpoint() {
        return mcpEndpoint;
    }

    /**
     * 变更广播源（subscriptions/listen 的数据源）
     */
    public McpChangeFeed getChangeFeed() {
        return changeFeed;
    }

    /**
     * 获取 SDK 服务（build 后有效）
     */
    public McpServer getServer() {
        return server;
    }

    @Override
    public ModernPromptRegistry getPromptRegistry() {
        return promptRegistry;
    }

    @Override
    public ModernResourceRegistry getResourceRegistry() {
        return resourceRegistry;
    }

    @Override
    public ModernToolRegistry getToolRegistry() {
        return toolRegistry;
    }

    @Override
    public Object build() {
        if (server == null) {
            server = serverBuilder.build();

            McpServerProperties.Modern modern = serverProperties.getModern();

            if (stdio) {
                stdioTransport = new StdioMcpTransport(server, McpJsonDefaults.getMapper());
            } else {
                Duration keepAlive = modern.getKeepAliveInterval();
                if (keepAlive != null && (keepAlive.isZero() || keepAlive.isNegative())) {
                    keepAlive = null;
                }

                httpTransport = WebRxModernServerTransport.builder(server)
                        .messageEndpoint(mcpEndpoint)
                        .securityValidator(securityValidator == null ? ServerTransportSecurityValidator.NOOP : securityValidator)
                        .keepAliveInterval(keepAlive)
                        .maxRequestSize(modern.getMaxRequestSize() > 0 ? modern.getMaxRequestSize() : WebRxModernServerTransport.DEFAULT_REQUEST_MAX_SIZE)
                        .blocking(modern.isBlocking())
                        .build();
            }

            log.info("Mcp-Server started, name={}, version={}, protocol=modern, channel={}, mcpEndpoint={}, toolRegistered={}, resourceRegistered={}, promptRegistered={}",
                    serverProperties.getName(),
                    serverProperties.getVersion(),
                    serverProperties.getChannel(),
                    this.mcpEndpoint,
                    toolRegistry.count(),
                    resourceRegistry.count(),
                    promptRegistry.count());

            if (Utils.isEmpty(modern.getRequestStateSecret())) {
                log.debug("Mcp-Server modern requestStateSecret is not set, a random per-instance key is used, name={}", serverProperties.getName());
            }

            //启动时提示：未配置传输安全校验器
            McpServerHost.warnIfNoop(log, serverProperties, this.mcpEndpoint, securityValidator);
        }

        return stdio ? stdioTransport : httpTransport;
    }

    @Override
    public void start() {
        build();

        if (stdio) {
            if (stdioDisposable == null) {
                stdioDisposable = stdioTransport.start().subscribe(
                        v -> {
                        },
                        err -> log.warn("Mcp-Server modern stdio transport failed: {}", err.getMessage(), err));
            }
        } else {
            httpTransport.setupHttpHandlers(Solon.app());
        }
    }

    @Override
    public void stop() {
        if (server == null) {
            return;
        }

        if (stdio) {
            //stdio 传输关闭时不会结束 listen 流，需先关闭服务
            server.closeGracefully();
            if (stdioTransport != null) {
                stdioTransport.closeGracefully().subscribe();
            }
            if (stdioDisposable != null) {
                stdioDisposable.dispose();
                stdioDisposable = null;
            }
        } else if (httpTransport != null) {
            httpTransport.closeGracefully();
            httpTransport.cleanupHttpHandlers(Solon.app());
        }
    }

    /**
     * 暂停（主要用于测试）
     */
    @Override
    public boolean pause() {
        IMcpHttpServerTransport tmp = httpTransport;

        if (tmp != null && Utils.isNotEmpty(Solon.app().router().findBy(tmp.getMcpEndpoint()))) {
            Solon.app().router().remove(tmp.getMcpEndpoint());
            return true;
        }

        return false;
    }

    /**
     * 恢复（主要用于测试）
     */
    @Override
    public boolean resume() {
        IMcpHttpServerTransport tmp = httpTransport;

        if (tmp != null && Utils.isEmpty(Solon.app().router().findBy(tmp.getMcpEndpoint()))) {
            tmp.setupHttpHandlers(Solon.app());
            return true;
        }

        return false;
    }
}
