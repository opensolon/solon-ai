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
     * 只带结论（缺省）
     */
    public static HistoryPolicy finalOnly() {
        return FinalOnlyHistoryPolicy.INSTANCE;
    }

    /**
     * 结论 + 工具记录
     */
    public static TieredHistoryPolicy digest() {
        return TieredHistoryPolicy.of(HistoryMode.DIGEST);
    }

    /**
     * 完整回放工具过程（opencode 方式；受预算约束）
     */
    public static TieredHistoryPolicy full() {
        return TieredHistoryPolicy.of(HistoryMode.FULL);
    }

    /**
     * 分层：最近 3 轮完整、之后 10 轮摘要、更早只留结论
     */
    public static TieredHistoryPolicy tiered() {
        return TieredHistoryPolicy.of(HistoryMode.TIERED);
    }

    /**
     * 模式的缺省策略
     */
    public static HistoryPolicy of(HistoryMode mode) {
        Objects.requireNonNull(mode, "mode");
        return mode == HistoryMode.FINAL ? finalOnly() : TieredHistoryPolicy.of(mode);
    }

    /**
     * 是否为 finalOnly（null 视为 finalOnly）
     */
    public static boolean isFinalOnly(@Nullable HistoryPolicy policy) {
        return policy == null || policy instanceof FinalOnlyHistoryPolicy;
    }

    /**
     * 内置策略所属的模式（null 视为 {@link HistoryMode#FINAL}；自定义策略返回 null）
     *
     * <p>{@link TieredHistoryPolicy} 按参数推导：{@code fullRuns=max} 为 FULL；{@code fullRuns=0, digestRuns=max} 为 DIGEST；
     * 其余为 TIERED。所以 {@code full().fullRuns(3)} 属于 TIERED。</p>
     */
    public static @Nullable HistoryMode modeOf(@Nullable HistoryPolicy policy) {
        if (isFinalOnly(policy)) {
            return HistoryMode.FINAL;
        } else if (policy instanceof TieredHistoryPolicy) {
            return ((TieredHistoryPolicy) policy).getMode();
        } else {
            return null;
        }
    }
}
