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
     * 旧协议（默认）
     */
    String LEGACY = "legacy";

    /**
     * 新协议（MCP 2026-07-28）
     */
    String MODERN = "modern";

    /**
     * 是否为新协议
     */
    static boolean isModern(String protocol) {
        return MODERN.equalsIgnoreCase(protocol);
    }
}
