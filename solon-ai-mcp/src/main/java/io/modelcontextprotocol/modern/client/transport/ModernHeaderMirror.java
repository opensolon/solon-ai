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

import io.modelcontextprotocol.modern.McpHttp.Headers;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把新协议请求镜像到 Streamable HTTP 传输的请求头
 *
 * <p>移植自 SDK 的 {@code McpHeaderMirror}（该类在 Java 8 版 mcp-core 中未提供）。</p>
 *
 * @author noear
 * @since 4.3
 */
public final class ModernHeaderMirror {
    private ModernHeaderMirror() {
    }

    /**
     * 请求的 Mcp-Method、MCP-Protocol-Version、Mcp-Name 与 Mcp-Param-{Name} 头（值已编码）
     */
    public static Map<String, String> headersOf(McpTransportRequest request) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(Headers.MCP_METHOD, request.method());
        headers.put(Headers.MCP_PROTOCOL_VERSION, request.protocolVersion());

        if (request.name() != null) {
            headers.put(Headers.MCP_NAME, encodeValue(request.name()));
        }

        for (Map.Entry<String, String> kv : request.paramHeaders().entrySet()) {
            headers.put(Headers.MCP_PARAM_PREFIX + kv.getKey(), encodeValue(kv.getValue()));
        }

        return headers;
    }

    /**
     * 编码 Mcp-Name 或 Mcp-Param-{Name} 的值
     *
     * <p>可安全作为普通头值的原样返回；否则为 {@code =?base64?} + UTF-8 字节的 Base64 + {@code ?=}。</p>
     */
    public static String encodeValue(String value) {
        if (isPlain(value)) {
            return value;
        }

        return Headers.BASE64_VALUE_PREFIX
                + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8))
                + Headers.BASE64_VALUE_SUFFIX;
    }

    /**
     * 普通值：可见 ASCII、空格与制表符，且首尾不能是空白（HTTP 会剥掉）。
     * 形似已编码的值也要编码，保证能解码回自身；空值也要编码（中间层可能丢弃空头）。
     */
    private static boolean isPlain(String value) {
        if (value.isEmpty() || isWhitespace(value.charAt(0)) || isWhitespace(value.charAt(value.length() - 1))) {
            return false;
        }

        if (value.startsWith(Headers.BASE64_VALUE_PREFIX) && value.endsWith(Headers.BASE64_VALUE_SUFFIX)) {
            return false;
        }

        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < 0x21 || c > 0x7E) && !isWhitespace(c)) {
                return false;
            }
        }

        return true;
    }

    private static boolean isWhitespace(char c) {
        return c == ' ' || c == '\t';
    }
}
