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
package io.modelcontextprotocol.modern.client.transport;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCMessage;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCResponse;
import io.modelcontextprotocol.modern.McpHttp;
import io.modelcontextprotocol.modern.client.McpClientException;
import io.modelcontextprotocol.modern.client.McpResponseLostException;
import io.modelcontextprotocol.util.Assert;
import org.noear.solon.net.http.HttpResponse;
import org.noear.solon.net.http.HttpUtils;
import org.noear.solon.net.http.HttpUtilsBuilder;
import org.noear.solon.net.http.textstream.ServerSentEvent;
import org.noear.solon.net.http.textstream.TextStreamUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 新协议（MCP 2026-07-28，modern）的 Streamable HTTP 客户端传输（基于 Solon HttpUtils）
 *
 * <p>每个请求一次 POST，服务端以一个 JSON 响应或一个仅属于该请求的事件流回答。传输不保存调用状态，
 * 多个客户端可以共享同一个传输（及其连接池）。对应 SDK 的 {@code HttpClientMcpTransport}
 * （该类在 Java 8 版 mcp-core 中未提供）。</p>
 *
 * @author noear
 * @since 4.3
 */
public class WebRxModernClientTransport implements McpClientTransport {
    private static final Logger log = LoggerFactory.getLogger(WebRxModernClientTransport.class);

    private static final String ACCEPT_VALUE = McpHttp.MediaTypes.APPLICATION_JSON + ", " + McpHttp.MediaTypes.TEXT_EVENT_STREAM;

    private final HttpUtilsBuilder httpBuilder;
    private final String endpoint;
    private final McpJsonMapper jsonMapper;
    private final List<RequestCustomizer> requestCustomizers;

    private WebRxModernClientTransport(Builder builder) {
        this.httpBuilder = builder.httpBuilder;
        this.endpoint = builder.endpoint;
        this.jsonMapper = builder.jsonMapper == null ? McpJsonDefaults.getMapper() : builder.jsonMapper;
        this.requestCustomizers = new ArrayList<>(builder.requestCustomizers);
    }

    /**
     * 创建构建器
     *
     * @param httpBuilder http 构建器（已配置 baseUri、超时、代理、ssl、公共头等）
     */
    public static Builder builder(HttpUtilsBuilder httpBuilder) {
        return new Builder(httpBuilder);
    }

    /**
     * 创建构建器
     *
     * @param url 完整地址（如 http://localhost:8080/mcp）
     */
    public static Builder builder(String url) {
        URI uri = URI.create(url);
        String baseUri = uri.getScheme() + "://" + uri.getRawAuthority();
        String endpoint = uri.getRawPath();
        if (uri.getRawQuery() != null && uri.getRawQuery().isEmpty() == false) {
            endpoint = endpoint + "?" + uri.getRawQuery();
        }

        return new Builder(new HttpUtilsBuilder().baseUri(baseUri)).endpoint(endpoint);
    }

    @Override
    public boolean mirrorsToolParams() {
        return true;
    }

    @Override
    public Flux<JSONRPCMessage> exchange(McpTransportRequest request) {
        return Flux.deferContextual(view -> {
            McpTransportContext transportContext = view.getOrDefault(McpTransportContext.KEY, McpTransportContext.EMPTY);

            final String json;
            try {
                json = jsonMapper.writeValueAsString(request.message());
            } catch (IOException e) {
                return Flux.error(e);
            }

            HttpUtils http = httpBuilder.build(endpoint)
                    .accept(ACCEPT_VALUE);

            for (Map.Entry<String, String> kv : ModernHeaderMirror.headersOf(request).entrySet()) {
                http.header(kv.getKey(), kv.getValue());
            }

            for (RequestCustomizer customizer : requestCustomizers) {
                customizer.customize(http, request, transportContext);
            }

            http.bodyOfJson(json);

            Flux<JSONRPCMessage> attempt = Mono.fromFuture(() -> http.execAsync("POST"))
                    .flatMapMany(response -> decode(request, response));

            return request.withRoundTimeout(attempt);
        });
    }

    private Flux<JSONRPCMessage> decode(McpTransportRequest request, HttpResponse response) {
        int code = response.code();

        if (code >= 200 && code < 300) {
            String contentType = response.contentType();

            if (contentType != null && contentType.toLowerCase().startsWith(McpHttp.MediaTypes.TEXT_EVENT_STREAM)) {
                //事件流：结束时由 TextStreamUtil 关闭响应，取消时中止连接（不能再 close，否则会阻塞到读超时）
                return eventStream(request, response);
            } else {
                return Mono.fromCallable(() -> {
                            try {
                                return deserialize(response.bodyAsString());
                            } finally {
                                closeQuietly(response);
                            }
                        })
                        .onErrorMap(err -> (err instanceof McpClientException) ? err : new McpResponseLostException(request.method(), err))
                        .flux();
            }
        }

        //错误状态：带 JSON-RPC 错误体的，作为错误响应发出（而不是错误信号）
        return Mono.fromCallable(() -> {
            String body = null;
            try {
                body = response.bodyAsString();
            } catch (IOException ignore) {
                //忽略
            } finally {
                closeQuietly(response);
            }

            if (body != null && body.trim().startsWith("{")) {
                try {
                    JSONRPCMessage message = JsonRpc.deserializeMessage(jsonMapper, body);
                    if (message instanceof JSONRPCResponse && ((JSONRPCResponse) message).error() != null) {
                        return message;
                    }
                } catch (Exception ignore) {
                    //不是 JSON-RPC 错误体
                }
            }

            throw new ModernHttpStatusException(request.method(), code, response.headerMap(), body);
        }).flux();
    }

    private Flux<JSONRPCMessage> eventStream(McpTransportRequest request, HttpResponse response) {
        AtomicBoolean responded = new AtomicBoolean(false);

        return TextStreamUtil.parseSseStream(response)
                .filter(this::isMessageEvent)
                .map(event -> deserialize(event.getData()))
                .takeUntil(message -> {
                    if (message instanceof JSONRPCResponse) {
                        responded.set(true);
                        return true;
                    } else {
                        return false;
                    }
                })
                .concatWith(Mono.defer(() -> {
                    if (responded.get()) {
                        return Mono.empty();
                    } else {
                        return Mono.error(new McpResponseLostException(request.method(),
                                new IOException("The event stream ended without a response")));
                    }
                }))
                .onErrorMap(err -> (err instanceof McpClientException) ? err : new McpResponseLostException(request.method(), err));
    }

    private boolean isMessageEvent(ServerSentEvent event) {
        String data = event.getData();
        if (data == null || data.isEmpty()) {
            //注释行、保活等
            return false;
        }

        String name = event.getEvent();
        return name == null || name.trim().isEmpty() || McpHttp.MESSAGE_EVENT.equals(name);
    }

    private JSONRPCMessage deserialize(String data) {
        try {
            return JsonRpc.deserializeMessage(jsonMapper, data);
        } catch (IOException e) {
            throw new IllegalStateException("Error parsing JSON-RPC message: " + data, e);
        }
    }

    private static void closeQuietly(HttpResponse response) {
        try {
            response.close();
        } catch (Throwable e) {
            log.trace("Failed to close response: {}", e.getMessage());
        }
    }

    /**
     * 请求定制器（在每次发送前调用，可用于添加鉴权等头；context 为本次调用的身份上下文）
     */
    @FunctionalInterface
    public interface RequestCustomizer {
        void customize(HttpUtils http, McpTransportRequest request, McpTransportContext context);
    }

    /**
     * 构建器
     */
    public static class Builder {
        private final HttpUtilsBuilder httpBuilder;
        private String endpoint = "/mcp";
        private McpJsonMapper jsonMapper;
        private final List<RequestCustomizer> requestCustomizers = new ArrayList<>();

        private Builder(HttpUtilsBuilder httpBuilder) {
            Assert.notNull(httpBuilder, "httpBuilder must not be null");
            this.httpBuilder = httpBuilder;
        }

        /**
         * 端点（相对 baseUri 的路径，默认 /mcp）
         */
        public Builder endpoint(String endpoint) {
            Assert.hasText(endpoint, "endpoint must not be empty");
            this.endpoint = endpoint;
            return this;
        }

        /**
         * JSON 映射器（默认 {@link McpJsonDefaults#getMapper()}）
         */
        public Builder jsonMapper(McpJsonMapper jsonMapper) {
            Assert.notNull(jsonMapper, "jsonMapper must not be null");
            this.jsonMapper = jsonMapper;
            return this;
        }

        /**
         * 添加请求定制器（按添加顺序执行）
         */
        public Builder requestCustomizer(RequestCustomizer requestCustomizer) {
            Assert.notNull(requestCustomizer, "requestCustomizer must not be null");
            this.requestCustomizers.add(requestCustomizer);
            return this;
        }

        public WebRxModernClientTransport build() {
            return new WebRxModernClientTransport(this);
        }
    }
}
