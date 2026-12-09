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
package org.noear.solon.ai.harness.command.builtin;

import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.command.AbsCommand;
import org.noear.solon.ai.harness.command.CommandInput;
import org.noear.solon.ai.harness.command.CommandOutput;
import org.noear.solon.ai.harness.i18n.HarnessI18n;
import org.noear.solon.ai.harness.i18n.HarnessI18nKeys;
import org.noear.solon.core.util.Assert;
import org.noear.solon.lang.Nullable;

import java.util.Locale;

/**
 * /init 命令：让模型调研仓库后生成或更新工作区根目录的 {@code AGENTS.md}（参考 opencode 的 /init）
 *
 * <pre>
 * 用法:
 *   /init                → 生成或更新 AGENTS.md
 *   /init &lt;侧重点&gt;       → 带上侧重点或约束（如「侧重测试规范」）
 * </pre>
 *
 * <p>只声明任务意图（与 Markdown 自定义命令相同），调研与写文件由模型用常规工具完成；
 * 生成的 AGENTS.md 由项目规范机制在以后的每个会话里注入。不做技术栈识别（模型自己读构建文件）。</p>
 *
 * @author noear
 * @since 4.3.0
 */
public class InitCommand extends AbsCommand {
    @Override
    public String name() {
        return "init";
    }

    @Override
    public String description(@Nullable Locale locale) {
        return HarnessI18n.get(locale, HarnessI18nKeys.COMMAND_INIT_DESCRIPTION);
    }

    @Override
    public String[] examples(@Nullable Locale locale) {
        return new String[]{
                "/init"
        };
    }

    /**
     * 只声明任务意图、不碰会话：无会话时二段任务走临时会话（与普通消息一致）
     */
    @Override
    public boolean requiresSession() {
        return false;
    }

    @Override
    public void execute(HarnessEngine engine, CommandInput input, CommandOutput output) {
        output.requestAgentTask(promptOf(input.getArgsJoined(), input.getLocale()), null);
    }

    /**
     * 交给模型的任务提示词
     *
     * @param args   用户给的侧重点或约束（可为空）
     * @param locale 语言
     */
    public static String promptOf(@Nullable String args, @Nullable Locale locale) {
        String focus = Assert.isEmpty(args) || args.trim().isEmpty()
                ? HarnessI18n.get(locale, HarnessI18nKeys.COMMAND_INIT_NO_ARGS)
                : args.trim();
        return HarnessI18n.fmt(locale, HarnessI18nKeys.COMMAND_INIT_PROMPT, "args", focus);
    }
}
