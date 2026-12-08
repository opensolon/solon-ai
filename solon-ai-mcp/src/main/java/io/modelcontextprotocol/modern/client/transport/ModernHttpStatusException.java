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

import io.modelcontextprotocol.modern.client.McpClientException;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 服务端以 HTTP 错误状态回答、且没有 JSON-RPC 错误体（如 401/403/5xx 页面）
 *
 * <p>对应 SDK 的 {@code McpHttpStatusException}（该类在 Java 8 版 mcp-core 中未提供）。</p>
 *
 * @author noear
 * @since 4.3
 */
public class ModernHttpStatusException extends McpClientException {
    private final int statusCode;
    private final Map<String, List<String>> headers;
    private final String body;

    public ModernHttpStatusException(String method, int statusCode, Map<String, List<String>> headers, String body) {
        super("MCP request " + method + " failed with HTTP status " + statusCode);
        this.statusCode = statusCode;
        this.headers = headers == null ? Collections.<String, List<String>>emptyMap() : headers;
        this.body = body;
    }

    /**
     * HTTP 状态码
     */
    public int statusCode() {
        return statusCode;
    }

    /**
     * 响应头
     */
    public Map<String, List<String>> headers() {
        return headers;
    }

    /**
     * 响应体（可能为 null）
     */
    public String body() {
        return body;
    }
}
