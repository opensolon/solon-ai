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
package org.noear.solon.ai.mcp.server.manager;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import org.noear.solon.Utils;
import org.noear.solon.ai.chat.prompt.FunctionPrompt;
import org.noear.solon.ai.chat.resource.FunctionResource;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.mcp.server.McpModernRequests;
import org.noear.solon.ai.mcp.server.McpServerContext;
import org.noear.solon.ai.mcp.server.McpServerProperties;
import org.noear.solon.core.handle.Context;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 新协议（modern）结果转换器
 *
 * <p>把 Solon 函数（FunctionTool / FunctionResource / FunctionPrompt）的返回值转为新协议结果：</p>
 * <ul>
 *     <li>返回值已是新协议类型（如 {@code CallToolOutcome}、{@code InputRequiredResult}），原样透传</li>
 *     <li>其它返回值复用 {@link McpResultResponder} 生成旧协议结果，再按 JSON 结构转换为新协议结果</li>
 * </ul>
 *
 * <p>因此同一套 {@code @ToolMapping} / {@code @ResourceMapping} / {@code @PromptMapping} 可以同时服务新旧两代协议。</p>
 *
 * @author noear
 * @since 4.3
 */
public final class ModernResultConverter {
    private static final McpJsonMapper jsonMapper = McpJsonDefaults.getMapper();
    private static final Object NULL_RESULT = new Object();

    private ModernResultConverter() {
    }

    /**
     * 工具调用
     */
    public static Mono<McpSchema.CallToolOutcome> callTool(McpServerProperties serverProps,
                                                            McpRequestContext ctx,
                                                            FunctionTool fun,
                                                            McpSchema.CallToolRequest request) {
        return invoke(ctx, request.inputResponses(), request.requestState(), () -> fun.handleAsync(request.arguments()))
                .flatMap(rst -> {
                    if (rst instanceof McpSchema.CallToolOutcome) {
                        return Mono.just((McpSchema.CallToolOutcome) rst);
                    }

                    return McpResultResponder.buildToolResult(serverProps, fun, rst, null)
                            .map(legacy -> (McpSchema.CallToolOutcome) convert(legacy, McpSchema.CallToolResult.class));
                })
                .onErrorResume(err -> {
                    if (err instanceof McpException) {
                        return Mono.error(err);
                    }

                    //工具出错：以 isError 结果返回（让模型可以修正调用）
                    return McpResultResponder.buildToolResult(serverProps, fun, null, err)
                            .map(legacy -> (McpSchema.CallToolOutcome) convert(legacy, McpSchema.CallToolResult.class));
                });
    }

    /**
     * 资源读取
     */
    public static Mono<McpSchema.ReadResourceOutcome> readResource(McpServerProperties serverProps,
                                                                   McpRequestContext ctx,
                                                                   FunctionResource fun,
                                                                   McpSchema.ReadResourceRequest request) {
        return invoke(ctx, request.inputResponses(), request.requestState(), () -> fun.handleAsync(request.uri()))
                .flatMap(rst -> {
                    if (rst instanceof McpSchema.ReadResourceOutcome) {
                        return Mono.just((McpSchema.ReadResourceOutcome) rst);
                    }

                    return McpResultResponder.buildResourceResult(serverProps, request.uri(), fun, rst, null)
                            .map(legacy -> (McpSchema.ReadResourceOutcome) convert(legacy, McpSchema.ReadResourceResult.class));
                })
                .onErrorMap(ModernResultConverter::toMcpException);
    }

    /**
     * 提示词获取
     */
    public static Mono<McpSchema.GetPromptOutcome> getPrompt(McpServerProperties serverProps,
                                                             McpRequestContext ctx,
                                                             FunctionPrompt fun,
                                                             McpSchema.GetPromptRequest request) {
        @SuppressWarnings({"unchecked", "rawtypes"})
        Map<String, Object> args = (Map) request.arguments();

        return invoke(ctx, request.inputResponses(), request.requestState(), () -> fun.handleAsync(args))
                .flatMap(rst -> {
                    if (rst instanceof McpSchema.GetPromptOutcome) {
                        return Mono.just((McpSchema.GetPromptOutcome) rst);
                    }

                    return McpResultResponder.buildPromptResult(serverProps, fun, rst, null)
                            .map(legacy -> (McpSchema.GetPromptOutcome) convert(legacy, McpSchema.GetPromptResult.class));
                })
                .onErrorMap(ModernResultConverter::toMcpException);
    }

    /**
     * 未知游标（规范要求以 invalid params 回答）
     */
    public static McpException invalidCursor(String cursor) {
        return McpException.invalidParams("Unknown cursor: " + cursor);
    }

    /**
     * 在 Solon 上下文中执行（让处理函数可以使用 Context.current()，读取请求头、参数等）
     *
     * <p>执行线程由 {@link McpRequestContext#isBlocking()} 决定（与 SDK 同步特性的规则一致）：
     * 阻塞调用方（blocking=true）在调用线程上执行；否则切到 boundedElastic，
     * 避免同步的 {@code @ToolMapping} 方法占用 HTTP 服务的请求线程。</p>
     */
    private static Mono<Object> invoke(McpRequestContext ctx,
                                       Map<String, Object> inputResponses,
                                       String requestState,
                                       Supplier<CompletableFuture<Object>> handler) {
        Mono<Object> mono = Mono.create(sink -> {
            McpServerContext serverContext = new McpServerContext(null, ctx.transportContext());
            serverContext.attrSet(McpModernRequests.ATTR_REQUEST_CONTEXT, ctx);
            if (inputResponses != null) {
                serverContext.attrSet(McpModernRequests.ATTR_INPUT_RESPONSES, inputResponses);
            }
            if (requestState != null) {
                serverContext.attrSet(McpModernRequests.ATTR_REQUEST_STATE, requestState);
            }

            Context.currentWith(serverContext, () -> {
                CompletableFuture<Object> future;
                try {
                    future = handler.get();
                } catch (Throwable e) {
                    sink.error(e);
                    return;
                }

                future.whenComplete((rst, err) -> {
                    if (err != null) {
                        sink.error(Utils.throwableUnwrap(err));
                    } else if (rst == null) {
                        sink.success(NULL_RESULT);
                    } else {
                        sink.success(rst);
                    }
                });
            });
        });

        if (ctx.isBlocking() == false) {
            mono = mono.subscribeOn(Schedulers.boundedElastic());
        }

        return mono.map(rst -> rst == NULL_RESULT ? "" : rst);
    }

    private static Throwable toMcpException(Throwable err) {
        if (err instanceof McpException) {
            return err;
        }

        err = Utils.throwableUnwrap(err);
        String message = err.getMessage() == null ? err.toString() : err.getMessage();
        return new McpException(McpSchema.ErrorCodes.INTERNAL_ERROR, message);
    }

    /**
     * 旧协议结果转为新协议结果（基于 JSON 结构）
     */
    static <T> T convert(Object legacy, Class<T> modernType) {
        return jsonMapper.convertValue(legacy, modernType);
    }
}
