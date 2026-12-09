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
package org.noear.solon.ai.mcp;

/**
 * Mcp 协议（规范修订版）
 *
 * <ul>
 *     <li>{@link #LEGACY}：旧协议（2025-11-25 及更早），有 initialize 握手与会话</li>
 *     <li>{@link #MODERN}：新协议（2026-07-28），无状态、无握手，每个请求在 _meta 中自带版本与能力</li>
 *     <li>{@link #AUTO}：自动协商（只用于客户端）：先用新协议的 server/discover 探测，服务端不支持时回退旧协议</li>
 * </ul>
 *
 * <p>channel 只表示传输方式，protocol 只表示协议版本，两者正交。新协议支持的 channel：
 * {@link McpChannel#STREAMABLE}（{@link McpChannel#STREAMABLE_STATELESS} 视同）与 {@link McpChannel#STDIO}。</p>
 *
 * @author noear
 * @since 4.3
 */
public interface McpProtocol {
    /**
     * 旧协议（服务端默认）
     */
    String LEGACY = "legacy";

    /**
     * 新协议（MCP 2026-07-28）
     */
    String MODERN = "modern";

    /**
     * 自动协商（客户端；先探测新协议，不支持时回退旧协议）
     */
    String AUTO = "auto";

    /**
     * 是否为新协议
     */
    static boolean isModern(String protocol) {
        return MODERN.equalsIgnoreCase(protocol);
    }

    /**
     * 是否为旧协议（显式声明）
     */
    static boolean isLegacy(String protocol) {
        return LEGACY.equalsIgnoreCase(protocol);
    }

    /**
     * 是否为自动协商（显式 auto，或未声明）
     */
    static boolean isAuto(String protocol) {
        return protocol == null || protocol.trim().isEmpty() || AUTO.equalsIgnoreCase(protocol.trim());
    }

    /**
     * 是否为可识别的取值（legacy / modern / auto，或未声明）
     */
    static boolean isValid(String protocol) {
        return isAuto(protocol) || isLegacy(protocol) || isModern(protocol);
    }
}
