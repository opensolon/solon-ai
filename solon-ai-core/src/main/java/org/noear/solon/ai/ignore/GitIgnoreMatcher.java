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

import java.nio.file.Path;

/**
 * 一次遍历用的 {@code .gitignore} 匹配器，由 {@link IgnoreRules#gitignoreMatcher(Path)} 取得。
 *
 * <p>只在一次遍历内使用：按目录记忆判定结果，遍历之后目录内容的变化不会被感知；非线程安全。</p>
 *
 * @author noear 2026-11-30
 * @since 4.2.0
 */
public interface GitIgnoreMatcher {
    /** 不做任何过滤（关闭「遵守 .gitignore」时使用） */
    GitIgnoreMatcher NONE = (path, directory) -> false;

    /**
     * 是否被 {@code .gitignore} 忽略（与 git 同口径：已跟踪的文件永不被忽略）。
     *
     * @param path      要判定的路径（相对路径按当前目录解析）
     * @param directory 是否目录（目录里有已跟踪的条目时不算忽略）
     */
    boolean isIgnored(Path path, boolean directory);
}
