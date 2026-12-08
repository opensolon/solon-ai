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

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCMessage;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCRequest;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCResponse;
import io.modelcontextprotocol.modern.McpHttp;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.ErrorCodes;
import io.modelcontextprotocol.modern.McpSchema.MetaKeys;
import io.modelcontextprotocol.server.transport.HeaderAccessor;
import org.noear.solon.core.handle.Context;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;

/**
 * 新协议（2026-07-28，modern）HTTP 传输的协议逻辑（与 Web 栈无关）
 *
 * <p>包括：请求头与请求体一致性校验、Mcp-Name 解码、JSON-RPC 错误码到 HTTP 状态码映射、SSE 分帧。
 * 参考 spring-ai 的 {@code ModernTransportSupport}（Java 8 改写）。仅供内部使用。</p>
 *
 * @author noear
 * @since 4.3
 */
final class ModernTransportSupport {
    /**
     * 保活注释标记（在帧流中出现时，表示需要输出一个 SSE 注释行）
     */
    static final Object KEEP_ALIVE = new Object();

    /**
     * 规范为错误码指定的 HTTP 状态；其它错误码使用 200
     */
    static final Map<Integer, Integer> DEFAULT_ERROR_STATUSES;

    static {
        Map<Integer, Integer> map = new HashMap<>();
        map.put(ErrorCodes.PARSE_ERROR, 400);
        map.put(ErrorCodes.INVALID_REQUEST, 400);
        map.put(ErrorCodes.INVALID_PARAMS, 400);
        map.put(ErrorCodes.HEADER_MISMATCH, 400);
        map.put(ErrorCodes.MISSING_REQUIRED_CLIENT_CAPABILITY, 400);
        map.put(ErrorCodes.UNSUPPORTED_PROTOCOL_VERSION, 400);
        map.put(ErrorCodes.METHOD_NOT_FOUND, 404);
        DEFAULT_ERROR_STATUSES = Collections.unmodifiableMap(map);
    }

    private ModernTransportSupport() {
    }

    static boolean isListen(JSONRPCRequest request) {
        return McpSchema.METHOD_SUBSCRIPTIONS_LISTEN.equals(request.method());
    }

    static int statusFor(Map<Integer, Integer> errorStatuses, JSONRPCResponse errorResponse) {
        if (errorResponse.error() == null || errorResponse.error().code() == null) {
            return 200;
        }

        Integer status = errorStatuses.get(errorResponse.error().code());
        return status == null ? 200 : status;
    }

    /**
     * 校验 Mcp-Method、MCP-Protocol-Version，以及（三个具名方法的）Mcp-Name 是否与请求体一致
     *
     * @param headerLookup   返回头的第一个值（没有时为 null）
     * @param jsonRpcRequest 解析后的请求体
     * @return 不一致的描述；一致时返回 null
     */
    static String validateHeaders(Function<String, String> headerLookup, JSONRPCRequest jsonRpcRequest) {
        String methodHeader = headerLookup.apply(McpHttp.Headers.MCP_METHOD);
        if (methodHeader == null) {
            return "Missing required header: " + McpHttp.Headers.MCP_METHOD;
        }
        if (!methodHeader.equals(jsonRpcRequest.method())) {
            return McpHttp.Headers.MCP_METHOD + " header does not match request method";
        }

        // 请求体中没有可读的版本时，交给 McpServer 的 _meta 校验（回答 -32602）
        String bodyVersion = protocolVersionFromMeta(jsonRpcRequest.params());
        if (bodyVersion != null) {
            String versionHeader = headerLookup.apply(McpHttp.Headers.MCP_PROTOCOL_VERSION);
            if (versionHeader == null) {
                return "Missing required header: " + McpHttp.Headers.MCP_PROTOCOL_VERSION;
            }
            if (!versionHeader.equals(bodyVersion)) {
                return McpHttp.Headers.MCP_PROTOCOL_VERSION + " header does not match _meta protocol version";
            }
        }

        String nameKey = nameKeyOf(jsonRpcRequest.method());
        if (nameKey == null || !(jsonRpcRequest.params() instanceof Map<?, ?>)) {
            return null;
        }

        Object expectedRaw = ((Map<?, ?>) jsonRpcRequest.params()).get(nameKey);
        if (!(expectedRaw instanceof String)) {
            return null;
        }

        String nameHeader = headerLookup.apply(McpHttp.Headers.MCP_NAME);
        if (nameHeader == null) {
            return "Missing required header: " + McpHttp.Headers.MCP_NAME;
        }

        // 使用 SDK 的解码器，保证与 SDK 传输接受/拒绝的值完全一致
        String decoded = McpHeaderDecoder.decodeValue(nameHeader.trim());
        if (decoded == null) {
            return McpHttp.Headers.MCP_NAME + " header has a malformed value";
        }
        if (!expectedRaw.equals(decoded)) {
            return McpHttp.Headers.MCP_NAME + " header does not match request name/uri";
        }
        return null;
    }

    static String nameKeyOf(String method) {
        if (McpSchema.METHOD_TOOLS_CALL.equals(method) || McpSchema.METHOD_PROMPTS_GET.equals(method)) {
            return "name";
        } else if (McpSchema.METHOD_RESOURCES_READ.equals(method)) {
            return "uri";
        } else {
            return null;
        }
    }

    static String protocolVersionFromMeta(Object params) {
        if (params instanceof Map<?, ?>) {
            Object meta = ((Map<?, ?>) params).get("_meta");
            if (meta instanceof Map<?, ?>) {
                Object version = ((Map<?, ?>) meta).get(MetaKeys.PROTOCOL_VERSION);
                if (version instanceof String) {
                    return (String) version;
                }
            }
        }
        return null;
    }

    /**
     * 是否为 JSON 内容类型（application/json 或 *+json）
     */
    static boolean isJsonContentType(String contentType) {
        if (contentType == null || contentType.isEmpty()) {
            return false;
        }

        int paramIdx = contentType.indexOf(';');
        String type = (paramIdx >= 0 ? contentType.substring(0, paramIdx) : contentType).trim().toLowerCase(Locale.ROOT);

        return McpHttp.MediaTypes.APPLICATION_JSON.equals(type)
                || (type.startsWith("application/") && type.endsWith("+json"));
    }

    /**
     * Solon 请求头访问器（值已去除首尾空白）
     */
    static HeaderAccessor headerAccessor(Context ctx) {
        return new HeaderAccessor() {
            @Override
            public List<String> getHeader(String name) {
                String[] values = ctx.headerValues(name);
                if (values == null || values.length == 0) {
                    return Collections.emptyList();
                }

                List<String> list = new ArrayList<>(values.length);
                for (String v : values) {
                    if (v != null) {
                        list.add(v.trim());
                    }
                }
                return list;
            }

            @Override
            public List<String> getHeaderNames() {
                return new ArrayList<>(ctx.headerNames());
            }
        };
    }

    /**
     * 流中的消息，在流打开期间每 keepAliveInterval 插入一个 {@link #KEEP_ALIVE} 标记（null 表示不保活）
     */
    static Flux<Object> frames(Flux<JSONRPCMessage> messages, Duration keepAliveInterval) {
        Flux<Object> events = messages.cast(Object.class);
        if (keepAliveInterval == null) {
            return events;
        }

        // 保活随流结束而结束；没有被请求的 tick 直接丢弃（避免慢客户端时 interval 溢出报错）
        return events.publish(shared -> shared.mergeWith(Flux.interval(keepAliveInterval)
                .onBackpressureDrop()
                .map(tick -> KEEP_ALIVE)
                .takeUntilOther(shared.then())));
    }

    static String toJson(McpJsonMapper jsonMapper, Object message) {
        try {
            return jsonMapper.writeValueAsString(message);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
