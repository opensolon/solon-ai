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

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.InputResponses;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import org.noear.solon.core.handle.Context;

import java.util.Map;

/**
 * 新协议（modern）请求访问工具
 *
 * <p>在 {@code @ToolMapping} / {@code @ResourceMapping} / {@code @PromptMapping} 方法内（新协议端点）使用，
 * 读取本次请求的协议数据与多轮往返（MRTR）的答复。在旧协议端点内调用时返回 null。</p>
 *
 * <pre>{@code
 * @ToolMapping(description = "订餐")
 * public CallToolOutcome book(int guests) {
 *     ElicitResult confirm = McpModernRequests.inputResponse("confirm", ElicitResult.class);
 *     if (confirm == null) {
 *         return InputRequiredResult.builder()
 *                 .elicit("confirm", ElicitFormRequest.builder("确认订 " + guests + " 人的桌？", schema).build())
 *                 .build();
 *     }
 *     ...
 * }
 * }</pre>
 *
 * @author noear
 * @since 4.3
 */
public final class McpModernRequests {
    /**
     * 请求上下文属性名
     */
    public static final String ATTR_REQUEST_CONTEXT = McpRequestContext.class.getName();
    /**
     * 多轮往返答复属性名
     */
    public static final String ATTR_INPUT_RESPONSES = McpRequestContext.class.getName() + ".inputResponses";
    /**
     * 多轮往返状态属性名（已由服务端验签解封）
     */
    public static final String ATTR_REQUEST_STATE = McpRequestContext.class.getName() + ".requestState";

    private McpModernRequests() {
    }

    /**
     * 是否为新协议请求
     */
    public static boolean isModern() {
        return requestContext() != null;
    }

    /**
     * 新协议请求上下文（协议版本、客户端能力、_meta、传输上下文等）
     */
    public static McpRequestContext requestContext() {
        Context ctx = Context.current();
        return ctx == null ? null : ctx.attr(ATTR_REQUEST_CONTEXT);
    }

    /**
     * 客户端声明的能力
     */
    public static McpSchema.ClientCapabilities clientCapabilities() {
        McpRequestContext rc = requestContext();
        return rc == null ? null : rc.clientCapabilities();
    }

    /**
     * 多轮往返的全部答复（首轮为 null）
     */
    public static Map<String, Object> inputResponses() {
        Context ctx = Context.current();
        return ctx == null ? null : ctx.attr(ATTR_INPUT_RESPONSES);
    }

    /**
     * 多轮往返的某个答复（首轮或没有该键时为 null）
     *
     * @param key  输入请求的键
     * @param type 答复类型（如 {@link McpSchema.ElicitResult}）
     */
    public static <T> T inputResponse(String key, Class<T> type) {
        return InputResponses.get(inputResponses(), key, type, McpJsonDefaults.getMapper());
    }

    /**
     * 多轮往返状态（服务端已验签；首轮为 null）
     */
    public static String requestState() {
        Context ctx = Context.current();
        return ctx == null ? null : ctx.attr(ATTR_REQUEST_STATE);
    }
}
