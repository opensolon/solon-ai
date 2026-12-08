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
package org.noear.solon.ai.mcp.server;

import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import lombok.Getter;
import lombok.Setter;
import org.noear.solon.ai.mcp.McpProtocol;

import java.time.Duration;
import java.util.List;

/**
 * Mcp 服务属性
 *
 * @author noear
 * @since 3.1
 */
@Setter
@Getter
public class McpServerProperties {
    /**
     * 服务名称
     */
    private String name = "Solon-Mcp-Server";

    /**
     * 服务端版本号
     */
    private String version = "1.0.0";

    /**
     * 通道
     */
    private String channel;

    /**
     * 协议（legacy 或 modern，默认 legacy）
     *
     * @since 4.3
     */
    private String protocol = McpProtocol.LEGACY;

    /**
     * 新协议（modern）专属配置
     *
     * @since 4.3
     */
    private Modern modern = new Modern();

    /**
     * mcp 端点（路径）
     */
    private String mcpEndpoint;

    /**
     * sse 端点（路径）
     *
     * @deprecated 3.5
     */
    @Deprecated
    private String sseEndpoint;

    /**
     * message 端点（路径）
     *
     * @deprecated 3.5
     */
    @Deprecated
    private String messageEndpoint;

    /**
     * 上下文路径（主要给 messageEndpoint 使用）
     *
     * @since 3.5
     * @deprecated 3.5
     */
    @Deprecated
    private String contextPath;

    /**
     * 服务器SSE心跳间隔（空表示不启用）
     */
    private Duration heartbeatInterval = Duration.ofSeconds(30);

    /**
     * 启用输出架构
     */
    private boolean enableOutputSchema;

    /**
     * 新协议（MCP 2026-07-28）专属配置
     *
     * @since 4.3
     */
    @Setter
    @Getter
    public static class Modern {
        /**
         * 接受并在 server/discover 中通告的协议版本（为空时用 SDK 默认：2026-07-28）
         */
        private List<String> supportedVersions;

        /**
         * server/discover 结果可被客户端缓存的时长（0 表示不缓存）
         */
        private Duration discoverTtl = Duration.ZERO;

        /**
         * server/discover 缓存范围
         */
        private CacheScope discoverCacheScope = CacheScope.PRIVATE;

        /**
         * tools/list、prompts/list、resources/list、resources/templates/list 可缓存时长（0 表示不缓存）
         */
        private Duration listTtl = Duration.ZERO;

        /**
         * 列表结果缓存范围（PUBLIC 仅用于与调用者无关的结果）
         */
        private CacheScope listCacheScope = CacheScope.PRIVATE;

        /**
         * 流式响应的保活注释间隔（0 或空表示不保活；仅 HTTP）
         */
        private Duration keepAliveInterval = Duration.ofSeconds(30);

        /**
         * 最大请求体（字节；仅 HTTP）
         */
        private int maxRequestSize = 16 * 1024 * 1024;

        /**
         * 多轮往返 requestState 的签名密钥（建议至少 32 字节；多实例部署必须一致；为空时每实例随机）
         */
        private String requestStateSecret;

        /**
         * requestState 有效期（为空时用 SDK 默认：10 分钟）
         */
        private Duration requestStateTtl;

        /**
         * 是否提供 subscriptions/listen（变更通知）
         */
        private boolean subscriptions = true;

        /**
         * 是否通告按资源订阅（resources.subscribe）
         */
        private boolean resourceSubscribe = false;

        /**
         * 是否阻塞模式（true：方法在请求线程上执行，可见过滤器设置的线程变量；
         * false：切到 boundedElastic，不占用请求线程；仅 HTTP）
         */
        private boolean blocking = false;
    }
}