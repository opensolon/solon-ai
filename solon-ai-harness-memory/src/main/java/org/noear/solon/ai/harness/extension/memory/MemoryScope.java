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
package org.noear.solon.ai.harness.extension.memory;

import org.noear.solon.lang.Preview;

/**
 * 记忆作用域（每个作用域对应一个挂载点，互不引用；各有一份 {@code MEMORY.md} 索引）
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
public enum MemoryScope {
    /** 同一用户、跨项目（缺省索引上限较小：每个项目都会加载） */
    USER("@user-memory", 100, 12_000),
    /** 本工作区（项目）；与 {@code @workspace-skills} / {@code @workspace-agents} 同一命名 */
    WORKSPACE("@workspace-memory", 200, 25_000);

    private final String alias;
    private final int defaultMaxLines;
    private final int defaultMaxChars;

    MemoryScope(String alias, int defaultMaxLines, int defaultMaxChars) {
        this.alias = alias;
        this.defaultMaxLines = defaultMaxLines;
        this.defaultMaxChars = defaultMaxChars;
    }

    /** 挂载别名（如 {@code @workspace-memory}） */
    public String getAlias() {
        return alias;
    }

    /** 索引缺省最多加载的行数 */
    public int getDefaultMaxLines() {
        return defaultMaxLines;
    }

    /** 索引缺省最多加载的字符数 */
    public int getDefaultMaxChars() {
        return defaultMaxChars;
    }

    /**
     * 路径是否落在本作用域的挂载内（{@code @user-memory} 与 {@code @user-memory/...}；不会把 {@code @user-memory-x} 误判进来）
     */
    public boolean owns(String path) {
        if (path == null) {
            return false;
        }
        String p = path.trim().replace('\\', '/');
        return p.equals(alias) || p.startsWith(alias + "/");
    }

    /**
     * 按路径找所属作用域
     *
     * @return 不属于任何记忆挂载时为 null
     */
    public static MemoryScope of(String path) {
        for (MemoryScope s : values()) {
            if (s.owns(path)) {
                return s;
            }
        }
        return null;
    }
}
