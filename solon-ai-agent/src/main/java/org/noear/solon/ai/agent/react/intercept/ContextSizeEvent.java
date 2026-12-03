/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.agent.react.intercept;

import org.noear.solon.ai.agent.react.AbsReActEvent;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.lang.Preview;

/**
 * 上下文大小状态块：向用户侧推送当前上下文的大小信息
 *
 * <p>在每次推理回合开始前由 {@link ContextCompressionInterceptor} 生成，
 * 让用户侧能感知到当前上下文的规模以及是否发生了压缩。
 *
 * @author noear
 * @since 4.0.0
 */
@Preview("4.0.0")
public class ContextSizeEvent extends AbsReActEvent {
    /**
     * 模型上下文长度
     */
    private final long contextLength;
    /**
     * 当前上下文的总消息数
     */
    private final int messageCount;
    /**
     * 当前上下文的总 token 数（估算）
     */
    private final int tokenCount;
    /**
     * 本次是否触发了压缩
     */
    private final boolean compressed;
    /**
     * 压缩前消息数（未压缩时为 0）
     */
    private final int beforeMessageCount;
    /**
     * 压缩后消息数（未压缩时为 0）
     */
    private final int afterMessageCount;
    /**
     * 压缩前 token 数（估算，未压缩时为 0）
     */
    private final int beforeTokenCount;
    /**
     * 压缩后 token 数（估算，未压缩时为 0）
     */
    private final int afterTokenCount;
    /**
     * 本次任务累计压缩次数（构造时的快照，已含本次）
     */
    private final int compressionCount;
    /**
     * 本次压缩的触发原因（未触发时为 NONE）
     */
    private final Trigger trigger;
    /**
     * 本次新生成摘要的 Token 数（估算，没有新摘要时为 0）
     */
    private final int summaryTokenCount;
    /**
     * 本次新摘要是否被截断过
     */
    private final boolean summaryTruncated;
    /**
     * 本次新摘要是否缺少内置模板的必写节
     */
    private final boolean summaryIncomplete;

    /**
     * 压缩触发原因
     *
     * @since 4.2.1
     */
    public enum Trigger {
        /** 未触发 */
        NONE,
        /** 可变消息条数超过触发阈值 */
        MESSAGES,
        /** Token 超过触发阈值 */
        TOKENS,
        /** 条数与 Token 同时超过 */
        MESSAGES_AND_TOKENS,
        /** 服务端报上下文超长后的强制压缩 */
        FORCE
    }

    public ContextSizeEvent(ReActTrace trace, long contextLength, int messageCount, int tokenCount,
                            boolean compressed,
                            int beforeMessageCount, int afterMessageCount,
                            int beforeTokenCount, int afterTokenCount) {
        this(trace, contextLength, messageCount, tokenCount, compressed,
                beforeMessageCount, afterMessageCount, beforeTokenCount, afterTokenCount,
                Trigger.NONE, 0, false, false);
    }

    /**
     * @since 4.2.1
     */
    public ContextSizeEvent(ReActTrace trace, long contextLength, int messageCount, int tokenCount,
                            boolean compressed,
                            int beforeMessageCount, int afterMessageCount,
                            int beforeTokenCount, int afterTokenCount,
                            Trigger trigger, int summaryTokenCount,
                            boolean summaryTruncated, boolean summaryIncomplete) {
        super(trace);

        this.trigger = trigger == null ? Trigger.NONE : trigger;
        this.summaryTokenCount = summaryTokenCount;
        this.summaryTruncated = summaryTruncated;
        this.summaryIncomplete = summaryIncomplete;

        this.contextLength = contextLength;
        this.messageCount = messageCount;
        this.tokenCount = tokenCount;
        this.compressed = compressed;
        this.beforeMessageCount = beforeMessageCount;
        this.afterMessageCount = afterMessageCount;
        this.beforeTokenCount = beforeTokenCount;
        this.afterTokenCount = afterTokenCount;
        this.compressionCount = trace.getCompressionCount();
    }

    /**
     * 模型上下文长度
     */
    public long getContextLength() {
        return contextLength;
    }

    /**
     * 获取当前上下文的总消息数
     */
    public int getMessageCount() {
        return messageCount;
    }

    /**
     * 获取当前上下文的总 token 数（估算）
     */
    public int getTokenCount() {
        return tokenCount;
    }

    /**
     * 本次是否触发了压缩
     */
    public boolean isCompressed() {
        return compressed;
    }

    /**
     * 获取压缩前消息数（未压缩时为 0）
     */
    public int getBeforeMessageCount() {
        return beforeMessageCount;
    }

    /**
     * 获取压缩后消息数（未压缩时为 0）
     */
    public int getAfterMessageCount() {
        return afterMessageCount;
    }

    /**
     * 获取压缩前 token 数（估算，未压缩时为 0）
     */
    public int getBeforeTokenCount() {
        return beforeTokenCount;
    }

    /**
     * 获取压缩后 token 数（估算，未压缩时为 0）
     */
    public int getAfterTokenCount() {
        return afterTokenCount;
    }

    /**
     * 获取本次任务累计的压缩次数（本次若发生压缩已计入）
     *
     * @since 4.2.1
     */
    public int getCompressionCount() {
        return compressionCount;
    }

    /**
     * 获取本次压缩的触发原因（未触发时为 NONE）
     *
     * @since 4.2.1
     */
    public Trigger getTrigger() {
        return trigger;
    }

    /**
     * 获取本次新生成摘要的 Token 数（估算，没有新摘要时为 0）
     *
     * @since 4.2.1
     */
    public int getSummaryTokenCount() {
        return summaryTokenCount;
    }

    /**
     * 本次新摘要是否被截断过（策略限长或拦截器预算）
     *
     * @since 4.2.1
     */
    public boolean isSummaryTruncated() {
        return summaryTruncated;
    }

    /**
     * 本次新摘要是否缺少内置模板的必写节（仅内置层级策略会标记）
     *
     * @since 4.2.1
     */
    public boolean isSummaryIncomplete() {
        return summaryIncomplete;
    }
}
