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

import org.noear.solon.ai.mount.source.MountSource;
import org.noear.solon.core.util.Assert;

import java.util.Objects;

/**
 * 用户级项目规范的来源（由宿主登记，见 {@code HarnessEngine.Builder#projectRulesSourceAdd}）。
 *
 * <p>引擎自己只读项目各层的 {@code AGENTS.md}；用户级规范（如 {@code ~/.xxx/AGENTS.md}，所有工作区都生效）
 * 的位置因产品而异，由宿主登记（参考 opencode / pi / deepseek-harness 的全局 AGENTS.md）。
 * 登记后排在项目各层之前，与项目各层一样：主代理与所有子代理都带上、每次运行现读、运行中途的变更以消息追加、计入总预算。</p>
 *
 * <p>不支持项目内工具专属目录里的规范（如 {@code .xxx/AGENTS.md}）：同行都没有这种位置，
 * 它与工作区根的 {@code AGENTS.md} 作用重复。</p>
 *
 * @author noear
 * @since 4.3.0
 */
public final class ProjectRulesSource {
    private final String path;
    private final MountSource source;
    private final String sourcePath;

    private ProjectRulesSource(String path, MountSource source, String sourcePath) {
        this.path = path;
        this.source = source;
        this.sourcePath = sourcePath;
    }

    /**
     * 用户级规范
     *
     * @param displayPath 展示给模型的路径（如 {@code ~/.soloncode/AGENTS.md}），也是去重与变更比较的键
     * @param source      文件所在的来源
     * @param path        文件在来源内的路径（如 {@code AGENTS.md}）
     */
    public static ProjectRulesSource ofUser(String displayPath, MountSource source, String path) {
        if (Assert.isEmpty(displayPath) || Assert.isEmpty(path)) {
            throw new IllegalArgumentException("displayPath and path are required");
        }
        return new ProjectRulesSource(displayPath, Objects.requireNonNull(source, "source"), path);
    }

    /**
     * 展示路径（来源行里的路径，也是去重与变更比较的键）
     */
    public String getPath() {
        return path;
    }

    /**
     * 文件所在的来源
     */
    MountSource getSource() {
        return source;
    }

    /**
     * 文件在来源内的路径
     */
    String getSourcePath() {
        return sourcePath;
    }

    @Override
    public String toString() {
        return "user:" + path;
    }
}
