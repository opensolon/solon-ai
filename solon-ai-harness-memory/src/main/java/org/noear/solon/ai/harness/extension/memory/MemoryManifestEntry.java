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

import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;

import java.time.Instant;

/**
 * 记忆清单中的一项（只取自文件头部的 frontmatter，不含正文）
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
public final class MemoryManifestEntry {
    private final MemoryScope scope;
    private final String path;
    private final String name;
    private final String description;
    private final String type;
    private final Instant lastModified;

    MemoryManifestEntry(MemoryScope scope, String path, String name, String description, String type, Instant lastModified) {
        this.scope = scope;
        this.path = path;
        this.name = name;
        this.description = description;
        this.type = type;
        this.lastModified = lastModified;
    }

    public MemoryScope getScope() {
        return scope;
    }

    /** 来源内路径（如 {@code user-prefers-terse.md}） */
    public String getPath() {
        return path;
    }

    /** 逻辑路径（如 {@code @workspace-memory/user-prefers-terse.md}） */
    public String getLogicalPath() {
        return scope.getAlias() + "/" + path;
    }

    /** frontmatter 的 name；缺失时为文件名（不含扩展名） */
    public String getName() {
        return name;
    }

    /** frontmatter 的 description；缺失时为正文首个非空行（截断） */
    public String getDescription() {
        return description;
    }

    /** frontmatter 的 metadata.type（或 type）；缺失时为 null */
    public @Nullable String getType() {
        return type;
    }

    public @Nullable Instant getLastModified() {
        return lastModified;
    }
}
