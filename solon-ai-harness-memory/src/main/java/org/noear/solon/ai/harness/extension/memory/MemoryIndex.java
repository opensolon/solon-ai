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

import java.util.Collections;
import java.util.List;

/**
 * 一个作用域的 {@code MEMORY.md} 索引（已去掉 frontmatter 与顶层 HTML 注释，并按上限截断）
 *
 * <p>另带索引与实际文件的对账结果：没写进索引的记忆文件（{@link #getOrphans()}）、索引指向但已不存在的文件
 * （{@link #getMissing()}）。索引由模型维护，漏改时靠这份对账让模型仍然看得到、并顺手补上。</p>
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
public final class MemoryIndex {
    private final MemoryScope scope;
    private final String content;
    private final String version;
    private final boolean truncated;
    private final int maxLines;
    private final int maxChars;
    private final List<MemoryManifestEntry> orphans;
    private final int orphanTotal;
    private final List<String> missing;

    MemoryIndex(MemoryScope scope, String content, String version, boolean truncated, int maxLines, int maxChars,
                List<MemoryManifestEntry> orphans, int orphanTotal, List<String> missing) {
        this.scope = scope;
        this.content = content;
        this.version = version;
        this.truncated = truncated;
        this.maxLines = maxLines;
        this.maxChars = maxChars;
        this.orphans = orphans == null ? Collections.emptyList() : Collections.unmodifiableList(orphans);
        this.orphanTotal = Math.max(orphanTotal, this.orphans.size());
        this.missing = missing == null ? Collections.emptyList() : Collections.unmodifiableList(missing);
    }

    static MemoryIndex empty(MemoryScope scope, int maxLines, int maxChars) {
        return new MemoryIndex(scope, "", "", false, maxLines, maxChars, null, 0, null);
    }

    public MemoryScope getScope() {
        return scope;
    }

    /** 加载进上下文的索引正文；索引不存在或为空时为空串 */
    public String getContent() {
        return content;
    }

    /** 版本（索引原文与文件列表的摘要，任一变化即变化；什么都没有时为空串） */
    public String getVersion() {
        return version;
    }

    /** 是否因超过上限被截断 */
    public boolean isTruncated() {
        return truncated;
    }

    /** 加载上限：行数 */
    public int getMaxLines() {
        return maxLines;
    }

    /** 加载上限：字符数 */
    public int getMaxChars() {
        return maxChars;
    }

    /** 不在索引里的记忆文件（最多列出若干个，见 {@link #getOrphanTotal()}） */
    public List<MemoryManifestEntry> getOrphans() {
        return orphans;
    }

    /** 不在索引里的记忆文件总数 */
    public int getOrphanTotal() {
        return orphanTotal;
    }

    /** 索引里指向的、但已不存在的文件（索引里写的相对路径） */
    public List<String> getMissing() {
        return missing;
    }

    /** 索引正文为空 */
    public boolean isEmpty() {
        return content.isEmpty();
    }
}
