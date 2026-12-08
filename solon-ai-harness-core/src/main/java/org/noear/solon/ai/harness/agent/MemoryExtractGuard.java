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
package org.noear.solon.ai.harness.agent;

import org.noear.solon.ai.agent.react.AbsReActInterceptor;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.task.ToolExchanger;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.harness.i18n.HarnessI18n;
import org.noear.solon.ai.talents.memory.extract.MemoryExtraction;

import java.util.Collection;
import java.util.Locale;
import java.util.Map;

/**
 * 后台记忆提取的工具守卫：只放行读写记忆目录的文件工具，其余一律拒绝（拒绝原因作为工具结果交给模型）。
 *
 * <p>与 {@code AgentPermissionGuard} 同一方式：预填工具结果，执行器见到预填结果就不会真正执行。</p>
 *
 * @author noear
 * @since 4.3.0
 */
final class MemoryExtractGuard extends AbsReActInterceptor {
    private final MemoryExtraction extraction;

    MemoryExtractGuard(MemoryExtraction extraction) {
        this.extraction = extraction;
    }

    @Override
    public void onActionStart(ReActTrace trace, Collection<ToolExchanger> toolCalls) {
        if (toolCalls == null) {
            return;
        }
        Locale locale = HarnessI18n.localeOf(trace);
        for (ToolExchanger ex : toolCalls) {
            guard(ex, locale);
        }
    }

    @Override
    public void onToolCallStart(ReActTrace trace, ToolExchanger toolExchanger) {
        guard(toolExchanger, HarnessI18n.localeOf(trace));
    }

    private void guard(ToolExchanger ex, Locale locale) {
        if (ex.getToolResult() != null) {
            return;
        }
        String reason = extraction.checkCall(ex.getToolName(), pathOf(ex.getArgs()), locale);
        if (reason != null) {
            ex.setToolResult(ToolResult.error(reason));
        }
    }

    static String pathOf(Map<String, Object> args) {
        if (args == null) {
            return null;
        }
        Object p = args.get("file_path");
        if (p == null) {
            p = args.get("path");
        }
        return p instanceof String ? (String) p : null;
    }
}
