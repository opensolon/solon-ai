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

import org.noear.solon.lang.Preview;

import java.util.Objects;

/** 
 * 来源无关的技能元数据；id 是可用于读取的唯一逻辑路径。 
 *
 * @author noear 
 * @since 4.1.1
 */
@Preview("4.1.1")
public final class SkillDescriptor {
    private final String id;
    private final String name;
    private final String description;
    private final String version;
    private final boolean modelInvocable;

    /**
     * 创建技能描述信息（模型可主动调用）。
     *
     * @param id 可用于读取技能的唯一逻辑路径
     * @param name 技能名称
     * @param description 技能描述
     * @param version 技能版本
     */
    public SkillDescriptor(String id, String name, String description, String version) {
        this(id, name, description, version, true);
    }

    /**
     * 创建技能描述信息。
     *
     * @param id 可用于读取技能的唯一逻辑路径
     * @param name 技能名称
     * @param description 技能描述
     * @param version 技能版本
     * @param modelInvocable 模型可否主动调用（frontmatter {@code disable-model-invocation: true} 时为 false）
     * @since 4.3.0
     */
    public SkillDescriptor(String id, String name, String description, String version, boolean modelInvocable) {
        this.id = Objects.requireNonNull(id, "id");
        this.name = Objects.requireNonNull(name, "name");
        this.description = description == null ? "" : description;
        this.version = version == null ? "" : version;
        this.modelInvocable = modelInvocable;
    }

    /**
     * 获取技能唯一逻辑路径。
     *
     * @return 技能唯一逻辑路径
     */
    public String getId() { return id; }

    /**
     * 获取技能名称。
     *
     * @return 技能名称
     */
    public String getName() { return name; }

    /**
     * 获取技能描述。
     *
     * @return 技能描述
     */
    public String getDescription() { return description; }

    /**
     * 获取技能版本。
     *
     * @return 技能版本
     */
    public String getVersion() { return version; }

    /**
     * 模型可否主动调用：为 false 时不进技能清单、技能工具也不加载它，只能由用户选定。
     *
     * @return 模型可主动调用时为 true
     * @since 4.3.0
     */
    public boolean isModelInvocable() { return modelInvocable; }
}
