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
package io.modelcontextprotocol.modern.server.transport;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCMessage;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCNotification;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCRequest;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCResponse;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCResponse.JSONRPCError;
import io.modelcontextprotocol.modern.McpHttp;
import io.modelcontextprotocol.modern.McpSchema.ErrorCodes;
import io.modelcontextprotocol.modern.server.McpHeaders;
import io.modelcontextprotocol.modern.server.McpRequestManager;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.McpTransportResponse;
import io.modelcontextprotocol.server.McpTransportContextExtractor;
import io.modelcontextprotocol.server.transport.IMcpHttpServerTransport;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityException;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityValidator;
import io.modelcontextprotocol.util.Assert;
import org.noear.solon.SolonApp;
import org.noear.solon.core.handle.Context;
import org.noear.solon.core.handle.Entity;
import org.noear.solon.core.handle.MethodType;
import org.noear.solon.core.handle.StatusCodes;
import org.noear.solon.rx.handle.RxEntity;
import org.noear.solon.web.sse.SseEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * 新协议（MCP 2026-07-28，modern）的 Solon Web 传输
 *
 * <p>无状态、只接受 POST，每次调用一个自包含的请求或通知。对照 spring-ai 的
 * {@code WebMvcModernServerTransport}（阻塞语义）与 {@code WebFluxMcpTransport}（非阻塞语义），
 * 合并为一个实现，通过 {@link Builder#blocking(boolean)} 切换：</p>
 *
 * <ul>
 *     <li>blocking=false（默认，WebFlux 语义）：一律走 {@link McpRequestManager#handle}，
 *     请求上下文的 {@code isBlocking()} 为 false，同步处理器切到 boundedElastic 执行，不占用请求线程</li>
 *     <li>blocking=true（WebMvc 语义）：普通请求走 {@link McpRequestManager#handleBlocking}，
 *     同步处理器在请求线程上执行（过滤器设置的线程变量可见）；{@code subscriptions/listen} 仍走异步</li>
 * </ul>
 *
 * <p>线程的切换由处理器按 {@code McpRequestContext#isBlocking()} 自行决定：SDK 的同步特性、
 * 以及 solon-ai-mcp 把 {@code @ToolMapping} 等适配成的异步处理器都遵守这一规则；
 * 直接注册的 SDK 原生异步处理器则在调用线程上执行，不应阻塞。</p>
 *
 * <p>认证与授权（含 401/403）应放在本传输前面的过滤器中。过滤器可以基于 {@code Mcp-Method} 与
 * {@code Mcp-Name} 头做决策：头与请求体不一致的请求会在分发前被拒绝（-32020）。</p>
 *
 * @author noear
 * @since 4.3
 */
public class WebRxModernServerTransport implements IMcpHttpServerTransport {
    private static final Logger log = LoggerFactory.getLogger(WebRxModernServerTransport.class);

    public static final int DEFAULT_REQUEST_MAX_SIZE = 16 * 1024 * 1024;
    public static final Duration DEFAULT_KEEP_ALIVE_INTERVAL = Duration.ofSeconds(30);

    private final McpRequestManager requestManager;
    private final McpJsonMapper jsonMapper;
    private final String mcpEndpoint;
    private final McpTransportContextExtractor<Context> contextExtractor;
    private final int maxRequestSize;
    private final ServerTransportSecurityValidator securityValidator;
    private final Duration keepAliveInterval;
    private final Map<Integer, Integer> errorStatuses;
    private final boolean blocking;

    private volatile boolean closing = false;

    private WebRxModernServerTransport(Builder builder) {
        this.requestManager = builder.requestManager;
        this.jsonMapper = builder.jsonMapper == null ? McpJsonDefaults.getMapper() : builder.jsonMapper;
        this.mcpEndpoint = builder.mcpEndpoint;
        this.contextExtractor = builder.contextExtractor;
        this.maxRequestSize = builder.maxRequestSize;
        this.securityValidator = builder.securityValidator;
        this.keepAliveInterval = builder.keepAliveInterval;
        this.errorStatuses = Collections.unmodifiableMap(new HashMap<>(builder.errorStatuses));
        this.blocking = builder.blocking;
    }

    /**
     * 创建构建器
     *
     * @param requestManager 请求管理器（通常为 {@link McpServer}）
     */
    public static Builder builder(McpRequestManager requestManager) {
        return new Builder(requestManager);
    }

    @Override
    public void setupHttpHandlers(SolonApp app) {
        if (app != null) {
            //新协议只接受 POST；其它方法统一回 405（在处理器内判断）
            app.router().add(this.mcpEndpoint, MethodType.ALL, this::handle);
        }
    }

    @Override
    public void cleanupHttpHandlers(SolonApp app) {
        if (app != null) {
            app.router().remove(this.mcpEndpoint);
        }
    }

    @Override
    public String getMcpEndpoint() {
        return mcpEndpoint;
    }

    /**
     * 是否为阻塞模式
     */
    public boolean isBlocking() {
        return blocking;
    }

    /**
     * 停止接收新请求；如果请求管理器为 {@link McpServer}，同时优雅结束活动的 {@code subscriptions/listen} 流
     */
    public void closeGracefully() {
        this.closing = true;
        if (this.requestManager instanceof McpServer) {
            ((McpServer) this.requestManager).closeGracefully();
        }
    }

    /**
     * 处理请求
     */
    public void handle(Context ctx) throws Throwable {
        if (closing) {
            ctx.status(StatusCodes.CODE_SERVICE_UNAVAILABLE);
            ctx.output("Server is shutting down");
            return;
        }

        if (MethodType.POST.name.equalsIgnoreCase(ctx.method()) == false) {
            //新协议不产生会话或可恢复流；旧协议的 GET/DELETE 一律 405
            ctx.status(StatusCodes.CODE_METHOD_NOT_ALLOWED);
            ctx.headerSet("Allow", "POST");
            return;
        }

        ctx.returnValue(doHandlePost(ctx));
    }

    private Mono<Entity> doHandlePost(Context ctx) {
        try {
            securityValidator.validateHeaders(ctx.headerMap().toValuesMap());
        } catch (ServerTransportSecurityException e) {
            String message = e.getMessage();
            return RxEntity.status(e.getStatusCode()).body(message != null ? message : "");
        }

        if (ModernTransportSupport.isJsonContentType(ctx.contentType()) == false) {
            return RxEntity.status(415).body("Unsupported Media Type: Content-Type must be application/json");
        }

        if (ctx.contentLength() > maxRequestSize) {
            return RxEntity.status(413).build();
        }

        final McpTransportContext transportContext = contextExtractor.extract(ctx);

        final String body;
        try {
            body = ctx.body();
        } catch (IOException e) {
            log.debug("Failed to read request body: {}", e.getMessage());
            return RxEntity.badRequest().build();
        }

        //没有 Content-Length 的请求体（如 chunked），读取后再兜底一次
        if (body != null && body.length() > maxRequestSize) {
            return RxEntity.status(413).build();
        }

        return handleBody(ctx, transportContext, body == null ? "" : body);
    }

    private Mono<Entity> handleBody(Context ctx, McpTransportContext transportContext, String body) {
        JSONRPCMessage message;
        try {
            message = JsonRpc.deserializeMessage(jsonMapper, body);
        } catch (JsonRpc.InvalidMessageException ex) {
            return errorEntity(JSONRPCResponse.error(ex.id(),
                    new JSONRPCError(ErrorCodes.INVALID_REQUEST, "Invalid JSON-RPC message")));
        } catch (IOException | RuntimeException ex) {
            return errorEntity(JSONRPCResponse.error(null, new JSONRPCError(ErrorCodes.PARSE_ERROR, "Parse error")));
        }

        if (message instanceof JSONRPCNotification) {
            return requestManager.handleNotification(transportContext, (JSONRPCNotification) message)
                    .then(RxEntity.accepted().build());
        }

        if (!(message instanceof JSONRPCRequest)) {
            return errorEntity(JSONRPCResponse.error(null, new JSONRPCError(ErrorCodes.INVALID_REQUEST,
                    "The server accepts either requests or notifications")));
        }

        final JSONRPCRequest jsonRpcRequest = (JSONRPCRequest) message;

        String headerMismatch = ModernTransportSupport.validateHeaders(ctx::header, jsonRpcRequest);
        if (headerMismatch != null) {
            return errorEntity(JSONRPCResponse.error(jsonRpcRequest.id(),
                    new JSONRPCError(ErrorCodes.HEADER_MISMATCH, headerMismatch)));
        }

        // 解码后的 Mcp-Name 与 Mcp-Param-* 头（放在用户 extractor 之后，保证此条目优先）
        McpHeaders mcpHeaders = McpHeaderDecoder.headers(ModernTransportSupport.headerAccessor(ctx));
        final McpTransportContext requestContext = transportContext
                .putAll(Collections.<String, Object>singletonMap(McpHeaders.TRANSPORT_CONTEXT_KEY, mcpHeaders));

        Mono<McpTransportResponse> resolved;
        if (blocking && ModernTransportSupport.isListen(jsonRpcRequest) == false) {
            resolved = requestManager.handleBlocking(requestContext, jsonRpcRequest);
        } else {
            resolved = requestManager.handle(requestContext, jsonRpcRequest);
        }

        return resolved.flatMap(this::toEntity)
                .contextWrite(c -> c.put(McpTransportContext.KEY, requestContext));
    }

    private Mono<Entity> toEntity(McpTransportResponse response) {
        if (response instanceof McpTransportResponse.Result) {
            return jsonEntity(StatusCodes.CODE_OK, ((McpTransportResponse.Result) response).response());
        }

        if (response instanceof McpTransportResponse.Error) {
            return errorEntity(((McpTransportResponse.Error) response).response());
        }

        McpTransportResponse.Streaming streaming = (McpTransportResponse.Streaming) response;

        return RxEntity.ok()
                .contentType(McpHttp.MediaTypes.TEXT_EVENT_STREAM)
                .headerSet("Cache-Control", "no-cache, no-transform")
                .headerSet("X-Accel-Buffering", "no")
                .body(events(streaming.messages()));
    }

    private Flux<SseEvent> events(Flux<JSONRPCMessage> messages) {
        // 先发一个注释行，让状态与响应头立即送出（避免慢请求时客户端等待头超时）
        return ModernTransportSupport.frames(messages, keepAliveInterval)
                .map(frame -> {
                    if (frame == ModernTransportSupport.KEEP_ALIVE) {
                        return new SseEvent().comment("");
                    } else {
                        return new SseEvent()
                                .name(McpHttp.MESSAGE_EVENT)
                                .data(ModernTransportSupport.toJson(jsonMapper, frame));
                    }
                })
                .startWith(new SseEvent().comment(""))
                // 流已开始：断开连接时可能还有错误在途，统一吸收
                .doOnError(ex -> log.debug("Streaming response ended early: {}", ex.getMessage()))
                .onErrorResume(ex -> Flux.empty());
    }

    private Mono<Entity> errorEntity(JSONRPCResponse response) {
        return jsonEntity(ModernTransportSupport.statusFor(errorStatuses, response), response);
    }

    private Mono<Entity> jsonEntity(int status, JSONRPCResponse response) {
        return Mono.fromCallable(() -> ModernTransportSupport.toJson(jsonMapper, response))
                .flatMap(json -> RxEntity.status(status)
                        .contentType(McpHttp.MediaTypes.APPLICATION_JSON)
                        .body(json));
    }

    /**
     * 构建器
     */
    public static class Builder {
        private final McpRequestManager requestManager;
        private McpJsonMapper jsonMapper;
        private String mcpEndpoint = "/mcp";
        private McpTransportContextExtractor<Context> contextExtractor = (ctx) -> {
            Map<String, Object> context = new HashMap<>();
            context.put(Context.class.getName(), ctx);
            return McpTransportContext.create(context);
        };
        private int maxRequestSize = DEFAULT_REQUEST_MAX_SIZE;
        private ServerTransportSecurityValidator securityValidator = ServerTransportSecurityValidator.NOOP;
        private Duration keepAliveInterval = DEFAULT_KEEP_ALIVE_INTERVAL;
        private final Map<Integer, Integer> errorStatuses = new HashMap<>(ModernTransportSupport.DEFAULT_ERROR_STATUSES);
        private boolean blocking = false;

        private Builder(McpRequestManager requestManager) {
            Assert.notNull(requestManager, "requestManager must not be null");
            this.requestManager = requestManager;
        }

        /**
         * JSON-RPC 消息的映射器（默认 {@link McpJsonDefaults#getMapper()}）
         */
        public Builder jsonMapper(McpJsonMapper jsonMapper) {
            Assert.notNull(jsonMapper, "jsonMapper must not be null");
            this.jsonMapper = jsonMapper;
            return this;
        }

        /**
         * MCP 端点路径（默认 /mcp）
         */
        public Builder messageEndpoint(String mcpEndpoint) {
            Assert.hasText(mcpEndpoint, "mcpEndpoint must not be empty");
            this.mcpEndpoint = mcpEndpoint;
            return this;
        }

        /**
         * 传输上下文提取器（默认把 Solon {@link Context} 以类名为键放入）
         */
        public Builder contextExtractor(McpTransportContextExtractor<Context> contextExtractor) {
            Assert.notNull(contextExtractor, "contextExtractor must not be null");
            this.contextExtractor = contextExtractor;
            return this;
        }

        /**
         * 最大请求体（字节），超过回 413（默认 16 MiB）
         */
        public Builder maxRequestSize(int maxRequestSize) {
            Assert.isTrue(maxRequestSize > 0, "maxRequestSize must be positive");
            this.maxRequestSize = maxRequestSize;
            return this;
        }

        /**
         * 请求头安全校验器（如 Origin/Host 防 DNS 重绑定）
         */
        public Builder securityValidator(ServerTransportSecurityValidator securityValidator) {
            Assert.notNull(securityValidator, "securityValidator must not be null");
            this.securityValidator = securityValidator;
            return this;
        }

        /**
         * SSE 保活注释间隔（null 表示不保活；默认 30 秒）
         */
        public Builder keepAliveInterval(Duration keepAliveInterval) {
            Assert.isTrue(keepAliveInterval == null || !(keepAliveInterval.isNegative() || keepAliveInterval.isZero()),
                    "keepAliveInterval must be positive");
            this.keepAliveInterval = keepAliveInterval;
            return this;
        }

        /**
         * JSON-RPC 错误码对应的 HTTP 状态（流开始前有效）
         */
        public Builder errorStatus(int code, int status) {
            Assert.isTrue(status >= 200 && status <= 599, "status must be a valid HTTP status");
            this.errorStatuses.put(code, status);
            return this;
        }

        /**
         * 是否阻塞模式（true：同步处理器在请求线程上执行，可见线程变量；
         * false：同步处理器切到 boundedElastic，不占用请求线程；默认 false）
         */
        public Builder blocking(boolean blocking) {
            this.blocking = blocking;
            return this;
        }

        public WebRxModernServerTransport build() {
            return new WebRxModernServerTransport(this);
        }
    }
}
