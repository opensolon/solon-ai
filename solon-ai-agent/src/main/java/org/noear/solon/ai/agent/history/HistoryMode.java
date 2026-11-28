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

import java.util.Locale;

/**
 * 内置历史模式（只是名字：持久化时存 {@link #code()}，如 {@code final|digest|full|tiered}；
 * 取策略用 {@link HistoryPolicies#of(HistoryMode)}，带参数的策略见 {@link HistoryPolicies}）
 *
 * @author noear
 * @since 4.2.0
 */
@Preview("4.2.0")
public enum HistoryMode {
    /** 只带结论 */
    FINAL("final"),
    /** 结论 + 工具记录 */
    DIGEST("digest"),
    /** 完整回放工具过程 */
    FULL("full"),
    /** 最近几轮完整、之后摘要、更早只留结论 */
    TIERED("tiered");

    private final String code;

    HistoryMode(String code) {
        this.code = code;
    }

    /**
     * 持久化用的小写名字
     */
    public String code() {
        return code;
    }

    /**
     * 按名字查找（不区分大小写，{@code finalOnly / final_only} 是 {@code final} 的别名；无法识别返回 null）
     */
    public static @Nullable HistoryMode of(@Nullable String name) {
        if (name == null) {
            return null;
        }

        String tmp = name.trim().toLowerCase(Locale.ROOT);
        if ("finalonly".equals(tmp) || "final_only".equals(tmp)) {
            return FINAL;
        }

        for (HistoryMode p : values()) {
            if (p.code.equals(tmp)) {
                return p;
            }
        }
        return null;
    }
}
