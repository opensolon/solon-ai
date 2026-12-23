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

import io.modelcontextprotocol.spec.McpSchema;
import org.noear.snack4.ONode;
import org.noear.solon.Utils;
import org.noear.solon.ai.chat.ChatRole;
import org.noear.solon.ai.chat.content.*;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.UserMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.chat.tool.ToolSchemaUtil;
import org.noear.solon.ai.mcp.exception.McpException;
import org.noear.solon.ai.chat.resource.ResourcePack;
import org.noear.solon.ai.mcp.server.McpServerProperties;
import org.noear.solon.ai.chat.prompt.FunctionPrompt;
import org.noear.solon.ai.chat.resource.FunctionResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.publisher.MonoSink;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.time.Instant;
import java.util.*;

/**
 * Mcp 结果响应器
 *
 * @author noear
 * @since 3.9.2
 */
public class McpResultResponder {
    private final static Logger LOG = LoggerFactory.getLogger(McpResultResponder.class);

    /**
     * 构建工具调用结果
     *
     * <p>不阻塞：可在任意线程（包括 Reactor 非阻塞线程）上组合使用。</p>
     *
     * @since 4.3
     */
    public static Mono<McpSchema.CallToolResult> buildToolResult(McpServerProperties serverProps, FunctionTool fun, Object rst, Throwable err) {
        return Mono.create(sink -> doToolResultResponse(sink, serverProps, fun, rst, err));
    }

    /**
     * 构建资源读取结果（出错时以错误信号结束）
     *
     * <p>不阻塞：可在任意线程（包括 Reactor 非阻塞线程）上组合使用。</p>
     *
     * @since 4.3
     */
    public static Mono<McpSchema.ReadResourceResult> buildResourceResult(McpServerProperties serverProps, String reqUri, FunctionResource fun, Object rst, Throwable err) {
        McpSchema.ReadResourceRequest req = new McpSchema.ReadResourceRequest(reqUri);
        return Mono.create(sink -> doResourceResultResponse(sink, serverProps, req, fun, rst, err));
    }

    /**
     * 构建提示词获取结果（出错时以错误信号结束）
     *
     * <p>不阻塞：可在任意线程（包括 Reactor 非阻塞线程）上组合使用。</p>
     *
     * @since 4.3
     */
    public static Mono<McpSchema.GetPromptResult> buildPromptResult(McpServerProperties serverProps, FunctionPrompt fun, Object rst, Throwable err) {
        return Mono.create(sink -> doPromptResultResponse(sink, serverProps, fun, rst, err));
    }

    /**
     * 工具对外声明的输出架构（未启用、为空、或根类型不是 object 时返回 null）
     *
     * <p>MCP 规范要求 outputSchema 的根类型为 object（structuredContent 必须是 JSON 对象）；
     * 返回值是 Object、集合、数组等时不声明输出架构，结果只以文本返回。</p>
     *
     * @since 4.3
     */
    public static String outputSchemaOf(McpServerProperties serverProps, FunctionTool fun) {
        if (serverProps == null || serverProps.isEnableOutputSchema() == false) {
            return null;
        }

        if (isMcpProtocolResult(fun.returnType())) {
            return null;
        }

        String schema = fun.outputSchema();
        if (Utils.isEmpty(schema)) {
            return null;
        }

        try {
            ONode node = ONode.ofJson(schema);
            if (node.isObject() && "object".equals(node.get("type").getString())) {
                removeRequired(node);
                return node.toJson();
            }
        } catch (RuntimeException ignore) {
            //非法架构不声明
        }

        return null;
    }

    private static boolean isMcpProtocolResult(Type type) {
        while (type instanceof ParameterizedType) {
            ParameterizedType parameterizedType = (ParameterizedType) type;
            Class<?> rawType = parameterizedType.getRawType() instanceof Class
                    ? (Class<?>) parameterizedType.getRawType() : null;
            if (rawType == null || parameterizedType.getActualTypeArguments().length != 1
                    || !(org.reactivestreams.Publisher.class.isAssignableFrom(rawType)
                    || java.util.concurrent.CompletionStage.class.isAssignableFrom(rawType))) {
                type = rawType == null ? type : rawType;
                break;
            }
            type = parameterizedType.getActualTypeArguments()[0];
        }

        if (!(type instanceof Class)) {
            return false;
        }

        Class<?> resultType = (Class<?>) type;
        return io.modelcontextprotocol.spec.McpSchema.CallToolResult.class.isAssignableFrom(resultType)
                || io.modelcontextprotocol.spec.McpSchema.Content.class.isAssignableFrom(resultType)
                || io.modelcontextprotocol.modern.McpSchema.CallToolOutcome.class.isAssignableFrom(resultType)
                || io.modelcontextprotocol.modern.McpSchema.Content.class.isAssignableFrom(resultType);
    }

    private static void removeRequired(ONode schema) {
        if (schema == null || !schema.isObject()) {
            return;
        }
        schema.getObject().remove("required");
        for (ONode child : schema.getObject().values()) {
            if (child.isObject()) {
                removeRequired(child);
            } else if (child.isArray()) {
                for (ONode item : child.getArray()) {
                    removeRequired(item);
                }
            }
        }
    }

    private static Object toStructuredValue(Object value) {
        if (value instanceof Date) {
            return Instant.ofEpochMilli(((Date) value).getTime()).toString();
        }
        if (value instanceof Map) {
            Map<Object, Object> converted = new LinkedHashMap<>();
            ((Map<?, ?>) value).forEach((key, item) -> converted.put(key, toStructuredValue(item)));
            return converted;
        }
        if (value instanceof Collection) {
            List<Object> converted = new ArrayList<>(((Collection<?>) value).size());
            for (Object item : (Collection<?>) value) {
                converted.add(toStructuredValue(item));
            }
            return converted;
        }
        if (value != null && value.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(value);
            List<Object> converted = new ArrayList<>(length);
            for (int i = 0; i < length; i++) {
                converted.add(toStructuredValue(java.lang.reflect.Array.get(value, i)));
            }
            return converted;
        }
        return value;
    }

    /**
     * 工具调用结果响应
     */
    public static void doToolResultResponse(MonoSink<McpSchema.CallToolResult> sink, McpServerProperties serverProps, FunctionTool fun, Object rst, Throwable err) {
        try {
            doToolResultResponse0(sink, serverProps, fun, rst, err);
        } catch (Throwable t) {
            // 异常可见
            LOG.error("MCP tool result response failed", t);

            try {
                t = Utils.throwableUnwrap(t);
                McpSchema.CallToolResult result = McpSchema.CallToolResult.builder()
                        .addTextContent(t.getMessage() == null ? t.toString() : t.getMessage())
                        .isError(true)
                        .meta(fun.meta())
                        .build();
                sink.success(result);
            } catch (Throwable ignore) {
                // 保证 Mono 终止
                sink.error(t);
            }
        }
    }

    /**
     * 工具调用结果响应
     */
    private static void doToolResultResponse0(MonoSink<McpSchema.CallToolResult> sink, McpServerProperties serverProps, FunctionTool fun, Object rst, Throwable err) {
        final McpSchema.CallToolResult result;

        if (err != null) {
            err = Utils.throwableUnwrap(err);
            result = McpSchema.CallToolResult.builder()
                    .addTextContent(err.getMessage() == null ? err.toString() : err.getMessage())
                    .isError(true)
                    .meta(fun.meta())
                    .build();

            //result = new McpSchema.CallToolResult(Arrays.asList(new McpSchema.TextContent(err.getMessage())), true, fun.meta());
        } else {
            if (rst instanceof McpSchema.CallToolResult) {
                result = (McpSchema.CallToolResult) rst;
            } else if (rst instanceof McpSchema.Content) {
                result = McpSchema.CallToolResult.builder()
                        .addContent((McpSchema.Content) rst)
                        .isError(false)
                        .meta(fun.meta())
                        .build();

                //result = new McpSchema.CallToolResult(Arrays.asList((McpSchema.Content) rst), false, fun.meta());
            } else if (rst instanceof ToolResult) {
                ToolResult toolResult = (ToolResult) rst;

                List<McpSchema.Content> contentList = new ArrayList<>();
                for (ContentBlock block1 : toolResult.getBlocks()) {
                    if (block1 instanceof TextBlock) {
                        contentList.add(new McpSchema.TextContent(null,
                                block1.getContent(),
                                block1.metas()));
                    } else if (block1 instanceof ImageBlock) {
                        contentList.add(new McpSchema.ImageContent(null,
                                block1.getContent(),
                                block1.getMimeType(),
                                block1.metas()));
                    } else if (block1 instanceof AudioBlock) {
                        contentList.add(new McpSchema.AudioContent(null,
                                block1.getContent(),
                                block1.getMimeType(),
                                block1.metas()));
                    }
                }

                result = McpSchema.CallToolResult.builder()
                        .content(contentList)
                        .isError(false)
                        .meta(fun.meta())
                        .build();

                //result = new McpSchema.CallToolResult(contentList, false, fun.meta());
            } else {
                String rstStr = ToolSchemaUtil.resultConvert(fun, rst);
                if (rstStr == null) {
                    rstStr = "";
                }

                if (outputSchemaOf(serverProps, fun) != null) {
                    if (rst == null) {
                        result = McpSchema.CallToolResult.builder()
                                .addTextContent("Tool returned null despite declaring an output schema")
                                .isError(true)
                                .meta(fun.meta())
                                .build();
                    } else {
                        Map<String, Object> map = ONode.ofBean(rst).toBean(Map.class);
                        map = (Map<String, Object>) toStructuredValue(map);
                        result = McpSchema.CallToolResult.builder()
                                .addTextContent(rstStr)
                                .isError(false)
                                .structuredContent(map)
                                .meta(fun.meta())
                                .build();
                    }

                    //result = new McpSchema.CallToolResult(Arrays.asList(new McpSchema.TextContent(rstStr)), false, map, fun.meta());
                } else {
                    result = McpSchema.CallToolResult.builder()
                            .addTextContent(rstStr)
                            .isError(false)
                            .meta(fun.meta())
                            .build();

                    //result = new McpSchema.CallToolResult(Arrays.asList(new McpSchema.TextContent(rstStr)), false, fun.meta());
                }
            }
        }

        sink.success(result);
    }

    /**
     * 资源读取结果响应
     */
    public static void doResourceResultResponse(MonoSink<McpSchema.ReadResourceResult> sink, McpServerProperties serverProps, McpSchema.ReadResourceRequest req, FunctionResource fun, Object rst, Throwable err) {
        if (err != null) {
            err = Utils.throwableUnwrap(err);
            sink.error(new McpException(err.getMessage(), err));
        } else {
            final McpSchema.ReadResourceResult result;

            if (rst instanceof McpSchema.ReadResourceResult) {
                result = (McpSchema.ReadResourceResult) rst;
            } else if (rst instanceof McpSchema.ResourceContents) {
                result = new McpSchema.ReadResourceResult(Arrays.asList((McpSchema.ResourceContents) rst), fun.meta());
            } else if (rst instanceof ResourcePack) {
                ResourcePack pack = (ResourcePack) rst;

                List<McpSchema.ResourceContents> resourceList = new ArrayList<>();
                for (ResourceBlock block1 : pack.getResources()) {
                    if (block1 instanceof TextBlock) {
                        resourceList.add(new McpSchema.TextResourceContents(req.uri(),
                                block1.getMimeType(),
                                block1.getContent(),
                                block1.metas()));
                    } else if (block1 instanceof BlobBlock) {
                        resourceList.add(new McpSchema.BlobResourceContents(req.uri(),
                                block1.getMimeType(),
                                block1.getContent(),
                                block1.metas()));
                    }
                }

                result = new McpSchema.ReadResourceResult(resourceList, fun.meta());
            } else if (rst instanceof TextBlock) {
                TextBlock res = (TextBlock) rst;
                result = new McpSchema.ReadResourceResult(Arrays.asList(new McpSchema.TextResourceContents(req.uri(),
                        fun.mimeType(),
                        res.getContent(),
                        res.metas())), fun.meta());
            } else if (rst instanceof BlobBlock) {
                BlobBlock res = (BlobBlock) rst;
                result = new McpSchema.ReadResourceResult(Arrays.asList(new McpSchema.BlobResourceContents(req.uri(),
                        fun.mimeType(),
                        res.getContent(),
                        res.metas())), fun.meta());
            } else if (rst instanceof byte[]) {
                String blob = Base64.getEncoder().encodeToString((byte[]) rst);

                result = new McpSchema.ReadResourceResult(Arrays.asList(new McpSchema.BlobResourceContents(req.uri(),
                        fun.mimeType(),
                        blob)), fun.meta());
            } else {
                String text = String.valueOf(rst);
                result = new McpSchema.ReadResourceResult(Arrays.asList(new McpSchema.TextResourceContents(req.uri(),
                        fun.mimeType(),
                        text)), fun.meta());
            }

            sink.success(result);
        }
    }

    /**
     * 提示词获取结果响应
     */
    public static void doPromptResultResponse(MonoSink<McpSchema.GetPromptResult> sink, McpServerProperties serverProps, FunctionPrompt fun, Object rst, Throwable err) {
        if (err != null) {
            err = Utils.throwableUnwrap(err);
            sink.error(new McpException(err.getMessage(), err));
        } else {
            McpSchema.GetPromptResult result = null;
            List<McpSchema.PromptMessage> promptMessages = new ArrayList<>();

            if (rst instanceof McpSchema.GetPromptResult) {
                result = (McpSchema.GetPromptResult) rst;
            } else if (rst instanceof McpSchema.PromptMessage) {
                promptMessages.add((McpSchema.PromptMessage) rst);
            } else if (rst instanceof Prompt) {
                Prompt prompt = (Prompt) rst;

                for (ChatMessage item : prompt.getMessages()) {
                    getMcpMessage(item, promptMessages);
                }

                result = new McpSchema.GetPromptResult(fun.description(), promptMessages, prompt.attrs());
            } else if (rst instanceof ChatMessage) {
                getMcpMessage((ChatMessage) rst, promptMessages);
            } else if (rst instanceof Collection) {
                for (Object item : (Collection) rst) {
                    if (item instanceof McpSchema.PromptMessage) {
                        promptMessages.add((McpSchema.PromptMessage) item);
                    } else if (item instanceof ChatMessage) {
                        getMcpMessage((ChatMessage) item, promptMessages);
                    }
                }
            } else {
                String text = rst.toString();
                promptMessages.add(new McpSchema.PromptMessage(McpSchema.Role.USER, new McpSchema.TextContent(text)));
            }

            if (result == null) {
                result = new McpSchema.GetPromptResult(fun.description(), promptMessages, fun.meta());
            }

            sink.success(result);
        }
    }

    private static void getMcpMessage(ChatMessage msg, List<McpSchema.PromptMessage> promptMessages) {
        if (msg.getRole() == ChatRole.ASSISTANT) {
            promptMessages.add(new McpSchema.PromptMessage(McpSchema.Role.ASSISTANT,
                    new McpSchema.TextContent(null,
                            msg.getContent(),
                            msg.getMetadata())));
        } else if (msg.getRole() == ChatRole.USER) {
            UserMessage userMessage = (UserMessage) msg;

            if (userMessage.isMultiModal() == false) {
                //单模态
                promptMessages.add(new McpSchema.PromptMessage(McpSchema.Role.USER,
                        new McpSchema.TextContent(null, msg.getContent(), msg.getMetadata())));
            } else {
                //多模态
                for (ContentBlock block1 : userMessage.getBlocks()) {
                    if (block1 instanceof TextBlock) {
                        //文本
                        TextBlock text = (TextBlock) block1;

                        promptMessages.add(new McpSchema.PromptMessage(McpSchema.Role.USER,
                                new McpSchema.TextContent(null,
                                        text.getContent(),
                                        text.metas())));
                    } else if (block1 instanceof ImageBlock) {
                        //图片
                        ImageBlock image = (ImageBlock) block1;

                        if (image.getData() != null) {
                            promptMessages.add(new McpSchema.PromptMessage(McpSchema.Role.USER,
                                    new McpSchema.ImageContent(null,
                                            image.getData(),
                                            image.getMimeType(),
                                            image.metas())));
                        } else {
                            promptMessages.add(new McpSchema.PromptMessage(McpSchema.Role.USER,
                                    new McpSchema.ImageContent(null,
                                            image.getUrl(),
                                            image.getMimeType(),
                                            image.metas())));
                        }
                    } else if (block1 instanceof AudioBlock) {
                        AudioBlock audio = (AudioBlock) block1;

                        if (audio.getData() != null) {
                            promptMessages.add(new McpSchema.PromptMessage(McpSchema.Role.USER,
                                    new McpSchema.AudioContent(null,
                                            audio.getData(),
                                            audio.getMimeType(),
                                            audio.metas())));
                        } else {
                            promptMessages.add(new McpSchema.PromptMessage(McpSchema.Role.USER,
                                    new McpSchema.AudioContent(null,
                                            audio.getUrl(),
                                            audio.getMimeType(),
                                            audio.metas())));
                        }
                    }
                }
            }
        }
    }
}