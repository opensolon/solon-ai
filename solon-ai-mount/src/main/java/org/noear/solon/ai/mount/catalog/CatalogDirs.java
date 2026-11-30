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
package org.noear.solon.ai.mount.catalog;

import org.noear.solon.ai.ignore.IgnoreRules;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * 技能 / 智能体目录扫描与技能文件清单共用的跳过名单（包内使用）。
 *
 * <p>参照 opencode 扫描配置目录时的做法：版本库目录 + {@code node_modules .venv venv __pycache__}。
 * 只收不可能放定义、又可能很大的目录；不收 {@code build}、{@code dist}，
 * 它们可能就是某个技能的名字，或者是技能自己的产物目录。</p>
 *
 * @author noear 2026-11-30
 * @since 4.2.0
 */
final class CatalogDirs {
    /** 跳过的目录名（只读） */
    static final Set<String> NAMES;

    static {
        Set<String> names = new HashSet<>(IgnoreRules.defaultIgnoredNames());
        names.addAll(Arrays.asList("node_modules", ".venv", "venv", "__pycache__"));
        NAMES = Collections.unmodifiableSet(names);
    }

    private CatalogDirs() {
    }
}
