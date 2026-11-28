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
package org.noear.solon.ai.agent.history;

import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.lang.Preview;

import java.util.List;
import java.util.Objects;

/**
 * 分层历史策略（digest / full / tiered 三个内置策略的共同实现，不可变）
 *
 * <p>按轮投影：最近 {@code fullRuns} 轮回放完整的工具过程，之后 {@code digestRuns} 轮回放「结论 + 工具记录」，
 * 更早的只回放结论，最多 {@code maxRuns} 轮。每一轮能回放到什么程度以它实际记录的内容为上限
 * （没有旁路日志就降为工具记录，没有工具记录就只有结论），因此存量会话可直接使用。
 * {@code digest} 即 {@code fullRuns=0, digestRuns=max}，{@code full} 即 {@code fullRuns=max}，
 * 所属模式按参数推导（见 {@link HistoryPolicies#modeOf(HistoryPolicy)}）。</p>
 *
 * <p>分层与丢弃的边界按 {@code alignStep} 轮跳动（而不是每轮移动一次），使同一块内的历史前缀只追加不改写，
 * 便于命中模型的前缀缓存。历史总量不超过压缩阈值（模型上下文 × 压缩比例，与上下文压缩同口径）的
 * {@code maxTokensPercent}%，超出时从最旧的一块开始逐级降档：完整 → 截断工具结果（{@code oldToolResultMaxChars}）
 * → 结论 + 工具记录 → 只留结论 → 丢弃；降完还有余量时，把最近丢弃的块按「只留结论」补回（放不下即停）。
 * 没超预算时什么都不截断。</p>
 *
 * @author noear
 * @since 4.2.0
 */
@Preview("4.2.0")
public final class TieredHistoryPolicy implements HistoryPolicy {
    public static final int UNLIMITED = Integer.MAX_VALUE;

    static final int DEFAULT_MAX_RUNS = 50;
    static final int DEFAULT_MAX_TOKENS_PERCENT = 30;
    static final int DEFAULT_OLD_TOOL_RESULT_MAX_CHARS = 2000;
    static final int DEFAULT_ALIGN_STEP = 4;

    private final int fullRuns;
    private final int digestRuns;
    private final int maxRuns;
    private final int maxTokensPercent;
    private final int oldToolResultMaxChars;
    private final int alignStep;

    TieredHistoryPolicy(int fullRuns, int digestRuns, int maxRuns,
                        int maxTokensPercent, int oldToolResultMaxChars, int alignStep) {
        this.fullRuns = Math.max(0, fullRuns);
        this.digestRuns = Math.max(0, digestRuns);
        this.maxRuns = Math.max(1, maxRuns);
        this.maxTokensPercent = Math.min(100, Math.max(1, maxTokensPercent));
        this.oldToolResultMaxChars = Math.max(0, oldToolResultMaxChars);
        this.alignStep = Math.max(1, alignStep);
    }

    static TieredHistoryPolicy of(HistoryMode mode) {
        switch (mode) {
            case DIGEST:
                return new TieredHistoryPolicy(0, UNLIMITED, DEFAULT_MAX_RUNS,
                        DEFAULT_MAX_TOKENS_PERCENT, DEFAULT_OLD_TOOL_RESULT_MAX_CHARS, DEFAULT_ALIGN_STEP);
            case TIERED:
                return new TieredHistoryPolicy(3, 10, DEFAULT_MAX_RUNS,
                        DEFAULT_MAX_TOKENS_PERCENT, DEFAULT_OLD_TOOL_RESULT_MAX_CHARS, DEFAULT_ALIGN_STEP);
            case FULL:
                return new TieredHistoryPolicy(UNLIMITED, 0, DEFAULT_MAX_RUNS,
                        DEFAULT_MAX_TOKENS_PERCENT, DEFAULT_OLD_TOOL_RESULT_MAX_CHARS, DEFAULT_ALIGN_STEP);
            default:
                throw new IllegalArgumentException("Not a tiered mode: " + mode);
        }
    }

    // --- 修改（返回新实例） ---

    /** 完整回放的最近轮数（{@link #UNLIMITED} 表示全部） */
    public TieredHistoryPolicy fullRuns(int val) {
        return new TieredHistoryPolicy(val, digestRuns, maxRuns, maxTokensPercent, oldToolResultMaxChars, alignStep);
    }

    /** 完整回放之后，按「结论 + 工具记录」回放的轮数（{@link #UNLIMITED} 表示全部） */
    public TieredHistoryPolicy digestRuns(int val) {
        return new TieredHistoryPolicy(fullRuns, val, maxRuns, maxTokensPercent, oldToolResultMaxChars, alignStep);
    }

    /**
     * 最多回放的轮数（缺省 50），超出的更早轮次直接丢弃。
     *
     * <p>它是硬上限，先于分层生效：小于 {@code fullRuns + digestRuns} 时，多出来的层会被截掉，不报错
     * （例如 {@code fullRuns(5).digestRuns(20).maxRuns(12)}，摘要层只剩约 8 轮，且没有「只留结论」层）；
     * 预算有余量时补回结论也只补这个范围内的轮次。边界按 {@code alignStep} 对齐，实际保留轮数会在
     * {@code maxRuns} 到 {@code maxRuns + alignStep - 1} 之间变化。不参与模式推导。</p>
     *
     * <p>控制历史量优先用 {@link #maxTokensPercent(int)}：它按 token 从最旧轮次开始逐级降档，能保住远处的结论。</p>
     */
    public TieredHistoryPolicy maxRuns(int val) {
        return new TieredHistoryPolicy(fullRuns, digestRuns, val, maxTokensPercent, oldToolResultMaxChars, alignStep);
    }

    /** 历史最多占压缩阈值（模型上下文 × 压缩比例）的百分比，[1, 100]（缺省 30） */
    public TieredHistoryPolicy maxTokensPercent(int val) {
        return new TieredHistoryPolicy(fullRuns, digestRuns, maxRuns, val, oldToolResultMaxChars, alignStep);
    }

    /** 超出预算时，较早轮次先把单个工具结果截到这个字符数，再降为工具记录；0 表示跳过这一级（缺省 2000） */
    public TieredHistoryPolicy oldToolResultMaxChars(int val) {
        return new TieredHistoryPolicy(fullRuns, digestRuns, maxRuns, maxTokensPercent, val, alignStep);
    }

    /** 分层与丢弃边界的跳动步长（轮），1 表示每轮移动（缺省 4） */
    public TieredHistoryPolicy alignStep(int val) {
        return new TieredHistoryPolicy(fullRuns, digestRuns, maxRuns, maxTokensPercent, oldToolResultMaxChars, val);
    }

    // --- 读取 ---

    /**
     * 所属的内置模式（按参数推导：{@code fullRuns=max} 为 FULL；{@code fullRuns=0, digestRuns=max} 为 DIGEST；其余为 TIERED）
     */
    HistoryMode getMode() {
        if (fullRuns == UNLIMITED) {
            return HistoryMode.FULL;
        } else if (fullRuns == 0 && digestRuns == UNLIMITED) {
            return HistoryMode.DIGEST;
        } else {
            return HistoryMode.TIERED;
        }
    }

    public int getFullRuns() {
        return fullRuns;
    }

    public int getDigestRuns() {
        return digestRuns;
    }

    public int getMaxRuns() {
        return maxRuns;
    }

    public int getMaxTokensPercent() {
        return maxTokensPercent;
    }

    public int getOldToolResultMaxChars() {
        return oldToolResultMaxChars;
    }

    public int getAlignStep() {
        return alignStep;
    }

    @Override
    public HistoryLevel requiredLevel() {
        if (fullRuns > 0) {
            return HistoryLevel.FULL;
        } else if (digestRuns > 0) {
            return HistoryLevel.DIGEST;
        } else {
            return HistoryLevel.FINAL;
        }
    }

    @Override
    public List<ChatMessage> load(HistoryLoadContext ctx) {
        return new HistoryLoader(this, ctx).load();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TieredHistoryPolicy)) return false;
        TieredHistoryPolicy that = (TieredHistoryPolicy) o;
        return fullRuns == that.fullRuns && digestRuns == that.digestRuns && maxRuns == that.maxRuns
                && maxTokensPercent == that.maxTokensPercent && oldToolResultMaxChars == that.oldToolResultMaxChars
                && alignStep == that.alignStep;
    }

    @Override
    public int hashCode() {
        return Objects.hash(fullRuns, digestRuns, maxRuns, maxTokensPercent, oldToolResultMaxChars, alignStep);
    }

    @Override
    public String toString() {
        return getMode().code() + "(fullRuns=" + runs(fullRuns) + ",digestRuns=" + runs(digestRuns)
                + ",maxRuns=" + maxRuns + ",maxTokensPercent=" + maxTokensPercent
                + ",oldToolResultMaxChars=" + oldToolResultMaxChars + ",alignStep=" + alignStep + ")";
    }

    private static String runs(int val) {
        return val == UNLIMITED ? "max" : String.valueOf(val);
    }
}
