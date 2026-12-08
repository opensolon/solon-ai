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
package org.noear.solon.ai.harness.extension.memory.i18n;

import org.noear.solon.lang.Preview;

/**
 * 长期记忆扩展的文案 key（资源见 {@link MemoryI18n}）
 *
 * <p>常量名 = key 转大写（"." 换成 "_"）。</p>
 *
 * @author noear
 * @since 4.2
 */
@Preview("4.2")
public final class MemoryI18nKeys {
    private MemoryI18nKeys() {
    }

    public static final String MEMORY_DESCRIPTION = "memory.description";
    public static final String MEMORY_INSTRUCTION_HEAD = "memory.instruction.head";
    public static final String MEMORY_INSTRUCTION_DIR_USER = "memory.instruction.dir_user";
    public static final String MEMORY_INSTRUCTION_DIR_WORKSPACE = "memory.instruction.dir_workspace";
    public static final String MEMORY_INSTRUCTION_FORMAT = "memory.instruction.format";
    public static final String MEMORY_INSTRUCTION_RULES = "memory.instruction.rules";
    public static final String MEMORY_INSTRUCTION_LAYERING = "memory.instruction.layering";
    public static final String MEMORY_INSTRUCTION_INDEX_TITLE = "memory.instruction.index_title";
    public static final String MEMORY_INDEX_EMPTY = "memory.index.empty";
    public static final String MEMORY_INDEX_TRUNCATED = "memory.index.truncated";
    public static final String MEMORY_INDEX_ORPHANS = "memory.index.orphans";
    public static final String MEMORY_INDEX_ORPHANS_MORE = "memory.index.orphans_more";
    public static final String MEMORY_INDEX_MISSING = "memory.index.missing";
    public static final String MEMORY_INDEX_UPDATE = "memory.index.update";
    public static final String MEMORY_EXTRACT_PROMPT = "memory.extract.prompt";
    public static final String MEMORY_EXTRACT_MANIFEST = "memory.extract.manifest";
    public static final String MEMORY_EXTRACT_MANIFEST_EMPTY = "memory.extract.manifest_empty";
    public static final String MEMORY_EXTRACT_DENIED = "memory.extract.denied";
    public static final String MEMORY_EXTRACT_SYSTEM = "memory.extract.system";
    public static final String MEMORY_COMMAND_DESCRIPTION = "memory.command.description";
    public static final String MEMORY_COMMAND_EXAMPLE_ARG = "memory.command.example_arg";
    public static final String MEMORY_COMMAND_PROMPT = "memory.command.prompt";
    public static final String MEMORY_COMMAND_MOVE = "memory.command.move";
    public static final String MEMORY_COMMAND_FINISH = "memory.command.finish";
    public static final String MEMORY_COMMAND_EXTRA = "memory.command.extra";
}
