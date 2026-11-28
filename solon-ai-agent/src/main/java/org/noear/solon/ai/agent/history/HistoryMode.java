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
 * 内置历史模式：新一轮请求里，往轮对话回放到什么程度（按从简到繁排列）
 *
 * <p>本枚举只是名字，不带参数：取缺省策略用 {@link HistoryPolicies#of(HistoryMode)}，要调参数用对应的工厂方法；
 * 持久化存 {@link #code()}，读回用 {@link #of(String)}。</p>
 *
 * <p>所有模式每轮都带用户提问与最终答复，区别只在附带多少工具过程。除 {@link #SIMPLE} 外，都按轮回放，
 * 受轮数上限与 token 预算约束（见 {@link TieredHistoryPolicy}），{@code sessionWindowSize} 只有 0（不带历史）生效。
 * 每轮能回放到什么程度，以它当时记录的档位（{@link HistoryLevel}）为上限，缺什么就降一级，所以存量会话可直接切换。</p>
 *
 * @author noear
 * @since 4.2.0
 */
@Preview("4.2.0")
public enum HistoryMode {
    /**
     * 精简（缺省）：只带往轮的用户提问与最终答复，不带工具过程
     *
     * <p>按 {@code sessionWindowSize} 条数截取；记录档位 {@link HistoryLevel#FINAL}。
     * 最省 token，适合问答与闲聊；代价是下一轮看不到上一轮查过、改过什么。
     * 工厂 {@link HistoryPolicies#simple()}。</p>
     */
    SIMPLE("simple"),

    /**
     * 摘要：每轮在最终答复后附一段工具记录（每次调用一行：工具名、参数摘要、结果摘要），不回放完整的工具结果
     *
     * <p>记录档位 {@link HistoryLevel#DIGEST}，任何会话实现都支持。花费比精简略多，
     * 能让模型知道往轮做过什么，适合多轮连续的任务。工厂 {@link HistoryPolicies#digest()}
     * （即 {@code fullRuns=0, digestRuns=max}）。</p>
     */
    DIGEST("digest"),

    /**
     * 分层：越近的轮次带得越全——缺省最近 3 轮完整回放，之后 10 轮按摘要，更早的只留问答
     *
     * <p>记录档位 {@link HistoryLevel#FULL}（{@code fullRuns=0} 时 DIGEST）。兼顾近期细节与 token 花费，适合编码类长会话。
     * 工厂 {@link HistoryPolicies#tiered()}；只要参数既不是「全部完整」也不是「全部摘要」，都归为本模式
     * （如 {@code full().fullRuns(3)}，见 {@link HistoryPolicies#modeOf(HistoryPolicy)}）。</p>
     */
    TIERED("tiered"),

    /**
     * 完整：每轮完整回放工具调用与结果
     *
     * <p>记录档位 {@link HistoryLevel#FULL}，需要会话支持旁路日志（{@link RunJournal}），不支持时按摘要回放。
     * 最费 token；超出预算时从最旧的轮次开始降档。工厂 {@link HistoryPolicies#full()}（即 {@code fullRuns=max}）。</p>
     */
    FULL("full");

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
     * 按名字查找（不区分大小写；空或无法识别时为缺省的 {@link #SIMPLE}，不为 null）
     */
    public static HistoryMode of(@Nullable String name) {
        if (name != null) {
            String tmp = name.trim().toLowerCase(Locale.ROOT);

            for (HistoryMode p : values()) {
                if (p.code.equals(tmp)) {
                    return p;
                }
            }
        }

        return SIMPLE;
    }
}
