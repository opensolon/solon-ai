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
package org.noear.solon.ai.agent.react.intercept.compress;

import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.intercept.CompressionContext;
import org.noear.solon.ai.agent.react.intercept.CompressionStrategy;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.core.util.Assert;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多策略级联压缩策略 (Composite Compression Strategy)
 * 核心逻辑：按顺序执行所有子策略，将各策略输出合并为一条摘要消息。
 *
 * <p>适合需要多层处理的场景，例如：先用 VectorStore 存档原始内容，
 * 再用 KeyInfoExtraction 提取关键信息，最后用 HierarchicalCompression 生成滚动摘要。
 * 每个子策略独立执行，互不干扰，结果按顺序以 Markdown 分割线拼接。
 *
 * <pre>{@code
 * // 1. 构建级联策略
 * CompressionStrategy composite = new CompositeCompressionStrategy()
 *     .addStrategy(new VectorStoreCompressionStrategy(myRepo)) // 先存档
 *     .addStrategy(new KeyInfoExtractionStrategy())     // 再提纯
 *     .addStrategy(new HierarchicalCompressionStrategy()); // 后压缩
 *
 * // 2. 注入拦截器
 * ContextCompressionInterceptor interceptor = new ContextCompressionInterceptor(12, 0.75D, composite);
 * }</pre>
 *
 * @author noear
 * @since 3.9.4
 */
public class CompositeCompressionStrategy implements CompressionStrategy {
    private final static Logger LOG = LoggerFactory.getLogger(CompositeCompressionStrategy.class);
    private final List<CompressionStrategy> strategies = new ArrayList<>();

    // 允许通过构造函数快速组合
    public CompositeCompressionStrategy(CompressionStrategy... strategies) {
        for (CompressionStrategy s : strategies) {
            addStrategy(s);
        }
    }

    public CompositeCompressionStrategy addStrategy(CompressionStrategy strategy) {
        if (strategy != null && strategy != this) { // 防环
            strategies.add(strategy);
        }
        return this;
    }

    @Override
    public ChatMessage compress(ChatModel chatModel, int maxRetries, ReActTrace trace,
                                List<ChatMessage> messagesToCompress, CompressionContext context) {
        if (messagesToCompress == null || messagesToCompress.isEmpty()) return null;

        StringBuilder buf = new StringBuilder(1024);
        Map<String, Object> mergedMetadata = null;
        for (CompressionStrategy strategy : strategies) {
            try {
                ChatMessage result = strategy.compress(chatModel, maxRetries, trace, messagesToCompress, context);
                if (result != null && Assert.isNotEmpty(result.getContent())) {
                    if (buf.length() > 0) {
                        buf.append("\n\n---\n\n"); // 使用明显的 Markdown 分割线
                    }

                    buf.append(result.getContent());

                    // 保留子策略的 metadata，后策略不覆盖先策略的同名键
                    Map<String, Object> subMeta = result.getMetadata();
                    if (subMeta != null && !subMeta.isEmpty()) {
                        if (mergedMetadata == null) {
                            mergedMetadata = new LinkedHashMap<>();
                        }
                        for (Map.Entry<String, Object> e : subMeta.entrySet()) {
                            mergedMetadata.putIfAbsent(e.getKey(), e.getValue());
                        }
                    }
                }
            } catch (Throwable e) { // 捕获 Throwable 确保绝对不崩溃
                LOG.error("Strategy [{}] execution failed", strategy.getClass().getSimpleName(), e);
            }
        }

        if (buf.length() == 0) {
            return null;
        }

        ChatMessage merged = ChatMessage.ofUser(buf.toString());
        // ⭐ 强制标记 META_COMPRESSED：
        //    子策略（如 VectorStore）可能返回不带标记的消息，若仅配单一此类策略，
        //    merged 会缺失 META_COMPRESSED，导致后续 convergeToBudget/滚动摧要把它当普通历史优先删除
        //    （归档提示消息被误删）。merged 作为压缩产物，必须统一携带该标记。
        merged.addMetadata(ContextCompressionInterceptor.META_COMPRESSED, 1);
        // 将子策略的其余 metadata 传递给合并后的消息（不覆盖已写入的 META_COMPRESSED）
        if (mergedMetadata != null) {
            for (Map.Entry<String, Object> e : mergedMetadata.entrySet()) {
                if (ContextCompressionInterceptor.META_COMPRESSED.equals(e.getKey())) {
                    continue;
                }
                merged.addMetadata(e.getKey(), e.getValue());
            }
        }
        return merged;
    }
}
