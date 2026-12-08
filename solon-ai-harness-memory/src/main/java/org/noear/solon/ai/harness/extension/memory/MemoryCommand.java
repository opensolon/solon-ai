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
package org.noear.solon.ai.harness.extension.memory;

import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.command.AbsCommand;
import org.noear.solon.ai.harness.command.CommandInput;
import org.noear.solon.ai.harness.command.CommandOutput;
import org.noear.solon.ai.harness.extension.memory.i18n.MemoryI18n;
import org.noear.solon.ai.harness.extension.memory.i18n.MemoryI18nKeys;
import org.noear.solon.core.util.Assert;
import org.noear.solon.lang.Nullable;

import java.util.List;
import java.util.Locale;

/**
 * {@code /memory}：整理长期记忆（合并重复、删除过时、修复索引并汇报），相当于手动触发的整合（ZCode 的 Dream）。
 *
 * <p>只声明任务意图（与 Markdown 命令同一方式），由引擎按普通消息执行；正文按实际启用的记忆目录生成，
 * 两个目录都启用时多一条「放错目录的移回」。参数作为补充要求拼在末尾（如 {@code /memory 删掉关于 JDK 的}）。</p>
 *
 * @author noear
 * @since 4.3.0
 */
class MemoryCommand extends AbsCommand {
    private final MemoryExtension memory;

    MemoryCommand(MemoryExtension memory) {
        this.memory = memory;
    }

    @Override
    public String name() {
        return "memory";
    }

    @Override
    public String description(@Nullable Locale locale) {
        return MemoryI18n.get(locale, MemoryI18nKeys.MEMORY_COMMAND_DESCRIPTION);
    }

    @Override
    public String[] examples(@Nullable Locale locale) {
        return new String[]{"/memory", "/memory <" + MemoryI18n.get(locale, MemoryI18nKeys.MEMORY_COMMAND_EXAMPLE_ARG) + ">"};
    }

    /** 只声明任务意图、不碰会话：无会话时二段任务走临时会话（与普通消息一致） */
    @Override
    public boolean requiresSession() {
        return false;
    }

    @Override
    public void execute(HarnessEngine engine, CommandInput input, CommandOutput output) throws Exception {
        output.requestAgentTask(renderPrompt(input.getLocale(), input.getArgsJoined()), null);
    }

    /**
     * 整理记忆的任务正文
     *
     * @param extra 用户的补充要求（可空）
     */
    String renderPrompt(@Nullable Locale locale, @Nullable String extra) {
        MemoryStore store = memory.getStore();
        List<MemoryScope> scopes = store.getScopes();

        StringBuilder dirs = new StringBuilder();
        for (MemoryScope scope : scopes) {
            if (dirs.length() > 0) {
                dirs.append(", ");
            }
            dirs.append('`').append(scope.getAlias()).append("/`");
        }

        StringBuilder sb = new StringBuilder();
        sb.append(MemoryI18n.fmt(locale, MemoryI18nKeys.MEMORY_COMMAND_PROMPT, "dirs", dirs));
        if (scopes.size() > 1) {
            sb.append('\n').append(MemoryI18n.fmt(locale, MemoryI18nKeys.MEMORY_COMMAND_MOVE,
                    "user", MemoryScope.USER.getAlias(), "workspace", MemoryScope.WORKSPACE.getAlias()));
        }
        sb.append('\n').append(MemoryI18n.get(locale, MemoryI18nKeys.MEMORY_COMMAND_FINISH));
        if (Assert.isNotEmpty(extra) && extra.trim().isEmpty() == false) {
            sb.append("\n\n").append(MemoryI18n.fmt(locale, MemoryI18nKeys.MEMORY_COMMAND_EXTRA, "extra", extra.trim()));
        }
        return sb.toString();
    }
}
