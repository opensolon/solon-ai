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
package org.noear.solon.ai.ignore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 一个 {@code .gitignore}（或 {@code .git/info/exclude}）解析后的规则表。
 *
 * <p>同一文件内<b>最后一条命中的规则</b>生效（取反规则命中即「放行」）。</p>
 *
 * @author noear 2026-11-30
 * @since 4.2.0
 */
final class GitIgnoreFile {
    static final GitIgnoreFile EMPTY = new GitIgnoreFile(Collections.<GitIgnoreRule>emptyList());

    private final List<GitIgnoreRule> rules;

    private GitIgnoreFile(List<GitIgnoreRule> rules) {
        this.rules = rules;
    }

    /**
     * 解析文件内容（按 {@code \n} 分行；开头的 UTF-8 BOM 忽略）。
     */
    static GitIgnoreFile parse(String content) {
        if (content == null || content.isEmpty()) {
            return EMPTY;
        }
        if (content.charAt(0) == '\uFEFF') {
            content = content.substring(1);
        }
        List<GitIgnoreRule> list = new ArrayList<>();
        int start = 0;
        int len = content.length();
        while (start <= len) {
            int end = content.indexOf('\n', start);
            if (end < 0) {
                end = len;
            }
            GitIgnoreRule rule = GitIgnoreRule.parse(content.substring(start, end));
            if (rule != null) {
                list.add(rule);
            }
            start = end + 1;
        }
        return list.isEmpty() ? EMPTY : new GitIgnoreFile(Collections.unmodifiableList(list));
    }

    /**
     * 判定。
     *
     * @param relPath 相对本文件所在目录的路径（{@code /} 分隔）
     * @param dir     是否目录
     * @return {@code TRUE} 忽略、{@code FALSE} 被取反规则放行、{@code null} 没有规则命中
     */
    Boolean match(String relPath, boolean dir) {
        int idx = relPath.lastIndexOf('/');
        String name = idx < 0 ? relPath : relPath.substring(idx + 1);
        for (int i = rules.size() - 1; i >= 0; i--) {
            GitIgnoreRule rule = rules.get(i);
            if (rule.matches(relPath, name, dir)) {
                return rule.isNegated() ? Boolean.FALSE : Boolean.TRUE;
            }
        }
        return null;
    }

    boolean isEmpty() {
        return rules.isEmpty();
    }

    int size() {
        return rules.size();
    }
}
