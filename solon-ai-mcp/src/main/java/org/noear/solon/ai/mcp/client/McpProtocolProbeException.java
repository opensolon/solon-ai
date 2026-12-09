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

/**
 * 自动协商时新协议（2026-07-28）探测失败的原因
 *
 * <p>两种协议都连不上时，{@link McpClientProvider} 原样抛出旧协议的异常，并把本异常挂在它的
 * {@link Throwable#getSuppressed()} 上；用 {@link #findIn(Throwable)} 取出。</p>
 *
 * @author noear
 * @since 4.3
 */
public class McpProtocolProbeException extends RuntimeException {
    public McpProtocolProbeException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * 从异常（含其 cause 链）的 suppressed 中找出探测失败的原因；没有时返回 null
     */
    public static McpProtocolProbeException findIn(Throwable error) {
        for (Throwable cur = error; cur != null; cur = cur.getCause() == cur ? null : cur.getCause()) {
            for (Throwable suppressed : cur.getSuppressed()) {
                if (suppressed instanceof McpProtocolProbeException) {
                    return (McpProtocolProbeException) suppressed;
                }
            }
        }
        return null;
    }
}
