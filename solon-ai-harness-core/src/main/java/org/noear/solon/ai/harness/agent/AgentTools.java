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

import org.noear.solon.ai.harness.HarnessEngine;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 子代理的可用工具（逻辑名），供子代理清单展示：主代理据此判断能否委派，不必去读定义文件。
 *
 * <p>与 {@link AgentFactory} 装配同口径：分组名（pi / * / **）展开，去掉定义自己禁用的与引擎全局禁用的，
 * edit 带出 read / write，未知名称不装配。另按子代理的实际可用性去掉：task（子代理不能再委派）、
 * 只有指令或拦截器、没有工具的（code / hitl）、未启用的（memory 需配记忆来源）；分组（如 {@code **}）展开出的 memory 子代理不要。
 * 扩展在 onAgentBuild 里另挂的工具不在此列。</p>
 *
 * @since 4.2.0
 */
final class AgentTools {
    private AgentTools() {
    }

    /**
     * @return 按声明顺序去重的可用工具；没有时为空列表
     */
    static List<String> availableOf(HarnessEngine engine, AgentDefinition definition) {
        Set<String> out = new LinkedHashSet<>();
        AgentDefinition.Metadata metadata = definition.getMetadata();
        Collection<String> tools = metadata.getTools();
        if (tools != null) {
            for (String raw : tools) {
                if (raw == null) {
                    continue;
                }
                for (String name : ToolName.expand(raw)) {
                    if (ToolName.isImplicitOnlyForMain(raw, name, false)) {
                        continue;
                    }
                    collect(engine, metadata, name, out);
                }
            }
        }
        return new ArrayList<>(out);
    }

    private static void collect(HarnessEngine engine, AgentDefinition.Metadata metadata, String name, Set<String> out) {
        Collection<String> own = metadata.getDisallowedTools();
        if ((own != null && own.contains(name)) || engine.getDisallowedTools().contains(name)) {
            return;
        }

        if (ToolName.isMapped(name) == false) {
            return;
        }

        switch (name) {
            case "edit":
                out.add(name);
                collect(engine, metadata, "read", out);
                collect(engine, metadata, "write", out);
                return;
            case "task":
            case "subagent":
                // 子代理里再委派会被拒绝（最多一层）
                return;
            case "memory":
                // 没有专用工具：可用时带出读写记忆要用的文件工具
                if (engine.getMemoryTalent() != null) {
                    collect(engine, metadata, "edit", out);
                    collect(engine, metadata, "rm", out);
                }
                return;
            default:
                break;
        }

        // 只有指令或拦截器、没有工具的（code / hitl）
        if (ToolName.runtimeNamesOf(name).isEmpty()) {
            return;
        }

        out.add(displayName(name));
    }

    /** 同义名归一为运行时可见的名字 */
    private static String displayName(String name) {
        switch (name) {
            case "list":
                return "ls";
            case "restapi":
                return "openapi";
            default:
                return name;
        }
    }
}
