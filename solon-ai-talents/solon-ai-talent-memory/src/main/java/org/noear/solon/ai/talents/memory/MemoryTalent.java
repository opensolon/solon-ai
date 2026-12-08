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
package org.noear.solon.ai.talents.memory;

import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.talent.AbsTalent;
import org.noear.solon.ai.i18n.AiI18n;
import org.noear.solon.ai.mount.Mount;
import org.noear.solon.ai.mount.MountType;
import org.noear.solon.ai.mount.source.MountSource;
import org.noear.solon.ai.talents.memory.i18n.MemoryI18n;
import org.noear.solon.ai.talents.memory.i18n.MemoryI18nKeys;
import org.noear.solon.core.util.Assert;
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 长期记忆才能（文件型记忆，参照 ZCode / Claude Code 的 auto memory）
 *
 * <ul>
 *   <li><b>存储</b>：{@link MemoryStore}，每个作用域一个挂载来源（{@link MemoryScope#WORKSPACE} 为 {@code @workspace-memory}、
 *   {@link MemoryScope#USER} 为 {@code @user-memory}，均可为 null）；每条记忆一个 md 文件
 *   （frontmatter：name / description / metadata.type），外加一份由模型维护的 {@code MEMORY.md} 索引。</li>
 *   <li><b>不提供工具</b>：模型用通用文件工具（read / write / edit / rm / glob / grep）按逻辑路径读写；
 *   本才能只出指令（固定规则 + 各作用域索引）。</li>
 *   <li><b>加载</b>：每次运行开始时读取各作用域的 {@code MEMORY.md}（按上限截断，并附索引与文件的对账提示）放进指令；
 *   记忆正文不自动注入，由模型看索引后按需读取。指令只随记忆文件变化，与用户输入无关。</li>
 * </ul>
 *
 * <p>运行中途的索引变化通知、每轮结束后的后台提取（见 {@code extract} 包）由宿主（如 harness）组装。</p>
 *
 * @author noear
 * @since 3.9.4
 */
@Preview("3.9.4")
public class MemoryTalent extends AbsTalent {
    /** 本次运行放进指令的各作用域索引版本（记在提示词属性上，供拦截器判断运行中途是否变化） */
    public static final String ATTR_RUN_INDEX = "memory.runIndex";

    private final MemoryStore store;

    /**
     * @param workspace 本工作区（项目）记忆来源（{@code @workspace-memory}）；为 null 时不启用
     * @param user      跨项目的用户记忆来源（{@code @user-memory}）；为 null 时不启用
     */
    public MemoryTalent(@Nullable MountSource workspace, @Nullable MountSource user) {
        this(new MemoryStore(workspace, user));
    }

    public MemoryTalent(MemoryStore store) {
        this.store = store;
    }

    /** 记忆存储（索引、清单、来源） */
    public MemoryStore getStore() {
        return store;
    }

    /**
     * 需要注册到挂载管理器的挂载（隐藏、可写；只由本才能的指令介绍给模型）
     */
    public List<Mount> getMounts() {
        List<Mount> list = new ArrayList<>();
        for (MemoryScope scope : store.getScopes()) {
            list.add(Mount.builder()
                    .alias(scope.getAlias())
                    .type(MountType.FILES)
                    .source(store.getSource(scope))
                    .writable(true)
                    .visible(false)
                    .enabled(true)
                    .build());
        }
        return list;
    }

    @Override
    public String description(Prompt prompt) {
        return MemoryI18n.get(AiI18n.localeOf(prompt), MemoryI18nKeys.MEMORY_DESCRIPTION);
    }

    /**
     * 指令：固定规则 + 各作用域索引（每次运行现读；只随记忆文件变化）。
     *
     * <p>有副作用：把本次各作用域索引版本记到 prompt 属性上（{@link #ATTR_RUN_INDEX}）。</p>
     */
    @Override
    public String getInstruction(Prompt prompt) {
        if (store.isEmpty()) {
            return null;
        }
        Locale locale = AiI18n.localeOf(prompt);

        StringBuilder sb = new StringBuilder();
        sb.append(renderRules(locale)).append("\n\n");
        sb.append(MemoryI18n.get(locale, MemoryI18nKeys.MEMORY_INSTRUCTION_INDEX_TITLE)).append("\n");

        Map<String, String> versions = new LinkedHashMap<>();
        for (MemoryScope scope : store.getScopes()) {
            MemoryIndex index = store.loadIndex(scope);
            versions.put(scope.name(), index.getVersion());
            sb.append(renderIndexBlock(index, locale)).append("\n");
        }
        if (prompt != null) {
            prompt.attrPut(ATTR_RUN_INDEX, versions);
        }
        return sb.toString();
    }

    /**
     * 固定规则（按实际启用的作用域拼接；与记忆内容无关）
     */
    public String renderRules(Locale locale) {
        StringBuilder sb = new StringBuilder();
        sb.append(MemoryI18n.get(locale, MemoryI18nKeys.MEMORY_INSTRUCTION_HEAD)).append("\n");
        if (store.hasScope(MemoryScope.USER)) {
            sb.append(MemoryI18n.fmt(locale, MemoryI18nKeys.MEMORY_INSTRUCTION_DIR_USER, "alias", MemoryScope.USER.getAlias())).append("\n");
        }
        if (store.hasScope(MemoryScope.WORKSPACE)) {
            sb.append(MemoryI18n.fmt(locale, MemoryI18nKeys.MEMORY_INSTRUCTION_DIR_WORKSPACE, "alias", MemoryScope.WORKSPACE.getAlias())).append("\n");
        }
        sb.append("\n").append(MemoryI18n.get(locale, MemoryI18nKeys.MEMORY_INSTRUCTION_FORMAT)).append("\n");
        sb.append(MemoryI18n.get(locale, MemoryI18nKeys.MEMORY_INSTRUCTION_RULES));
        if (store.getScopes().size() > 1) {
            sb.append("\n").append(MemoryI18n.fmt(locale, MemoryI18nKeys.MEMORY_INSTRUCTION_LAYERING,
                    "user", MemoryScope.USER.getAlias(), "workspace", MemoryScope.WORKSPACE.getAlias()));
        }
        return sb.toString();
    }

    /**
     * 渲染一个作用域的索引块（{@code <memory-index path="...">...</memory-index>}），含截断警告与对账提示
     */
    public String renderIndexBlock(MemoryIndex index, Locale locale) {
        String path = index.getScope().getAlias() + "/" + MemoryStore.INDEX_FILE;
        StringBuilder body = new StringBuilder(index.getContent());
        if (index.isEmpty() && index.getOrphans().isEmpty()) {
            body.append(MemoryI18n.get(locale, MemoryI18nKeys.MEMORY_INDEX_EMPTY));
        }

        if (index.isTruncated()) {
            body.append("\n\n").append(MemoryI18n.fmt(locale, MemoryI18nKeys.MEMORY_INDEX_TRUNCATED,
                    "path", path, "lines", index.getMaxLines(), "chars", index.getMaxChars()));
        }

        if (index.getOrphans().isEmpty() == false) {
            if (body.length() > 0) {
                body.append("\n\n");
            }
            StringBuilder list = new StringBuilder();
            for (MemoryManifestEntry e : index.getOrphans()) {
                if (list.length() > 0) {
                    list.append('\n');
                }
                list.append("> - `").append(e.getLogicalPath()).append('`');
                if (Assert.isNotEmpty(e.getDescription())) {
                    list.append(": ").append(e.getDescription());
                }
            }
            body.append(MemoryI18n.fmt(locale, MemoryI18nKeys.MEMORY_INDEX_ORPHANS, "path", path, "list", list));
            int more = index.getOrphanTotal() - index.getOrphans().size();
            if (more > 0) {
                body.append("\n").append(MemoryI18n.fmt(locale, MemoryI18nKeys.MEMORY_INDEX_ORPHANS_MORE, "count", more));
            }
        }

        if (index.getMissing().isEmpty() == false) {
            StringBuilder list = new StringBuilder();
            for (String m : index.getMissing()) {
                if (list.length() > 0) {
                    list.append(", ");
                }
                list.append('`').append(m).append('`');
            }
            body.append("\n\n").append(MemoryI18n.fmt(locale, MemoryI18nKeys.MEMORY_INDEX_MISSING, "path", path, "list", list));
        }

        return "<memory-index path=\"" + path + "\">\n"
                + body.toString().replace("</memory-index", "<\\/memory-index")
                + "\n</memory-index>";
    }

    /**
     * 运行中途索引有变化（如后台提取写入）时追加给模型的消息正文
     */
    public String renderIndexUpdate(MemoryIndex index, Locale locale) {
        return MemoryI18n.fmt(locale, MemoryI18nKeys.MEMORY_INDEX_UPDATE,
                "path", index.getScope().getAlias() + "/" + MemoryStore.INDEX_FILE) + "\n" + renderIndexBlock(index, locale);
    }
}
