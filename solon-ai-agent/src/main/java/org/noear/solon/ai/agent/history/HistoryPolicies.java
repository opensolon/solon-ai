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

import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;

import java.util.Objects;

/**
 * 内置历史策略工厂
 *
 * <pre>{@code
 * ReActAgent.of(model)
 *     .historyPolicy(HistoryPolicies.tiered().fullRuns(3).digestRuns(10))
 *     .build();
 * }</pre>
 *
 * @author noear
 * @since 4.2.0
 */
@Preview("4.2.0")
public final class HistoryPolicies {
    private HistoryPolicies() {
    }

    /**
     * 精简（缺省；对应 {@link HistoryMode#SIMPLE}）：只回放往轮的用户提问与最终答复，按 {@code sessionWindowSize} 条数截取
     *
     * <p>没有可调参数，也是其它策略加载失败时的兜底。</p>
     */
    public static HistoryPolicy simple() {
        return SimpleHistoryPolicy.INSTANCE;
    }

    /**
     * 摘要（对应 {@link HistoryMode#DIGEST}）：每轮回放「结论 + 工具记录」，不回放完整的工具结果
     *
     * <p>缺省 {@code fullRuns=0, digestRuns=max}，其余参数同 {@link TieredHistoryPolicy}（maxRuns=50、maxTokensPercent=30）。</p>
     */
    public static TieredHistoryPolicy digest() {
        return TieredHistoryPolicy.of(HistoryMode.DIGEST);
    }

    /**
     * 分层（对应 {@link HistoryMode#TIERED}）：最近 3 轮完整、之后 10 轮摘要、更早只留问答
     *
     * <p>缺省 {@code fullRuns=3, digestRuns=10}，可按需调整；调成 {@code fullRuns=max} 或 {@code fullRuns=0, digestRuns=max}
     * 后分别归为 FULL 或 DIGEST。</p>
     */
    public static TieredHistoryPolicy tiered() {
        return TieredHistoryPolicy.of(HistoryMode.TIERED);
    }

    /**
     * 完整（对应 {@link HistoryMode#FULL}）：每轮完整回放工具调用与结果
     *
     * <p>缺省 {@code fullRuns=max}；受预算约束，超出时从最旧的轮次开始降档。</p>
     */
    public static TieredHistoryPolicy full() {
        return TieredHistoryPolicy.of(HistoryMode.FULL);
    }

    /**
     * 模式的缺省策略
     */
    public static HistoryPolicy of(HistoryMode mode) {
        Objects.requireNonNull(mode, "mode");
        return mode == HistoryMode.SIMPLE ? HistoryPolicies.simple() : TieredHistoryPolicy.of(mode);
    }

    /**
     * 内置策略所属的模式（null 视为 {@link HistoryMode#SIMPLE}；自定义策略返回 null）
     *
     * <p>{@link TieredHistoryPolicy} 按参数推导：{@code fullRuns=max} 为 FULL；{@code fullRuns=0, digestRuns=max} 为 DIGEST；
     * 其余为 TIERED。所以 {@code full().fullRuns(3)} 属于 TIERED。</p>
     *
     * <p>供界面展示与持久化反查；运行时只调用 {@link HistoryPolicy#load}，不按类型分支。</p>
     */
    public static @Nullable HistoryMode modeOf(@Nullable HistoryPolicy policy) {
        if (policy == null || policy instanceof SimpleHistoryPolicy) {
            return HistoryMode.SIMPLE;
        } else if (policy instanceof TieredHistoryPolicy) {
            return ((TieredHistoryPolicy) policy).getMode();
        } else {
            return null;
        }
    }
}
