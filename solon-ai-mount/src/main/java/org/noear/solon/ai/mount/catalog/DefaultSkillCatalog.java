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

import org.noear.solon.ai.mount.*;
import org.noear.solon.ai.mount.source.FindOptions;
import org.noear.solon.ai.mount.source.MountEntry;
import org.noear.solon.ai.mount.source.MountSource;
import org.noear.solon.ai.ignore.IgnoreRules;
import org.noear.solon.ai.util.Markdown;
import org.noear.solon.ai.util.MarkdownUtil;
import org.noear.snack4.ONode;
import org.noear.solon.core.util.Assert;
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/**
 * 基于 MountSource 的默认技能目录。
 *
 * <p>创建时订阅 {@link MountManager} 的挂载变更（{@link MountListener}），技能挂载注册/移除（或同名技能挂载被替换）后自动刷新，普通文件挂载的变更不触发重扫；
 * 技能禁用列表（4.2.0 起从 MountManager 移入）也由本目录维护，{@link #isAllowed} 据此过滤。</p>
 *
 * @author noear
 * @since 4.1.1
 */
@Preview("4.1.1")
public class DefaultSkillCatalog implements SkillCatalog {
    private static final Logger LOG = LoggerFactory.getLogger(DefaultSkillCatalog.class);
    private final MountManager mountManager;
    private volatile Map<String, SkillRecord> skills = Collections.emptyMap();
    private volatile Map<String, SkillRecord> shortNames = Collections.emptyMap();
    private final Set<String> disallowSkills = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    /**
     * 刷新锁。
     *
     * <p>临界区内要逐个挂载扫盘读 SKILL.md（远程挂载还会走网络），属于持锁 I/O。
     * 用 {@link ReentrantLock} 而非方法监视器：在支持虚拟线程的 JDK（21–23）上，
     * 进入被占用的监视器会钉住载体线程。快照字段均为 volatile，去掉监视器不影响可见性。</p>
     */
    private final ReentrantLock refreshLock = new ReentrantLock();

    /**
     * 技能文件清单的排除规则：引擎下发的规则（未注入时用官方默认）并入 {@link CatalogDirs#NAMES}。
     *
     * <p>清单给模型看、有 500 条名额，技能包里的 {@code node_modules}、{@code .venv} 不该进去；
     * 只并入与发现阶段相同的窄名单，不跳过 {@code dist}、{@code build}（可能是技能自己的产物目录）。</p>
     */
    private volatile IgnoreRules ignoreRules = IgnoreRules.defaults().ignore(CatalogDirs.NAMES);

    /**
     * 设置排除规则（由 harness 引擎统一下发，热更新）。技能文件清单会再并入 {@link CatalogDirs#NAMES}。
     */
    public DefaultSkillCatalog ignoreRules(IgnoreRules rules) {
        if (rules != null) {
            this.ignoreRules = rules.ignore(CatalogDirs.NAMES);
        }
        return this;
    }

    /**
     * 创建目录、立即扫描所有技能来源，并订阅挂载变更。
     *
     * @param mountManager 挂载管理器
     */
    public DefaultSkillCatalog(MountManager mountManager) {
        this.mountManager = mountManager;
        refresh();
        mountManager.addListener(new MountListener() {
            @Override
            public void onMountRegistered(Mount mount) {
                onMountChanged(mount);
            }

            @Override
            public void onMountRemoved(Mount mount) {
                onMountChanged(mount);
            }
        });
    }

    /**
     * 挂载变更时只在可能影响本目录时刷新：变更的是技能挂载，或当前快照里还有该别名的技能
     * （同名的技能挂载被非技能挂载替换时，监听器只拿到新挂载）。普通文件挂载的注册/移除不再触发全量重扫。
     *
     * @param mount 发生变更的挂载（注册时为新挂载，移除时为被移除的挂载）
     */
    private void onMountChanged(Mount mount) {
        if (mount.getType() == MountType.SKILLS) {
            refreshByMount(mount.getAlias());
            return;
        }
        // 在刷新锁内判定：若有进行中的刷新（可能正在扫描刚被替换的旧技能挂载），等它提交后再看快照
        refreshLock.lock();
        try {
            if (hasRecordsOf(mount.getAlias())) {
                refreshByMount(mount.getAlias());
            }
        } finally {
            refreshLock.unlock();
        }
    }

    /**
     * 当前快照里是否有来自指定挂载的技能。
     *
     * @param alias 规范化后的挂载别名（带 {@code @}）
     * @return 有记录时为 true
     */
    private boolean hasRecordsOf(String alias) {
        if (alias == null) {
            return false;
        }
        String prefix = alias + "/";
        for (String id : skills.keySet()) {
            if (id.equals(alias) || id.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 获取禁用技能的别名路径集合（只读快照）。
     *
     * @since 4.2.0
     */
    public Set<String> getDisallowSkills() {
        return Collections.unmodifiableSet(new java.util.LinkedHashSet<>(disallowSkills));
    }

    /**
     * 按别名路径禁用技能；空路径不作处理。
     *
     * @param aliasPath 技能别名路径
     * @since 4.2.0
     */
    public void disallowSkill(String aliasPath) {
        if (Assert.isEmpty(aliasPath) == false) {
            disallowSkills.add(aliasPath);
        }
    }

    /**
     * 按别名路径允许技能；空路径不作处理。
     *
     * @param aliasPath 技能别名路径
     * @since 4.2.0
     */
    public void allowSkill(String aliasPath) {
        if (Assert.isEmpty(aliasPath) == false) {
            disallowSkills.remove(aliasPath);
        }
    }

    /**
     * 替换禁用技能的别名路径集合；传入 null 时清空。
     *
     * @param aliasPaths 技能别名路径集合
     * @since 4.2.0
     */
    public void setDisallowSkills(Collection<String> aliasPaths) {
        disallowSkills.clear();
        if (aliasPaths != null) {
            disallowSkills.addAll(aliasPaths);
        }
    }

    /**
     * 判断技能是否被禁用。
     *
     * @param aliasPath 技能别名路径
     * @return 是否被禁用
     * @since 4.2.0
     */
    public boolean isSkillDisallowed(String aliasPath) {
        return aliasPath != null && disallowSkills.contains(aliasPath);
    }

    /**
     * 全量扫描已启用的技能挂载，并重建标识及唯一短名索引。
     */
    @Override
    public void refresh() {
        refreshLock.lock();
        try {
            Map<String, SkillRecord> result = new LinkedHashMap<>();
            for (Mount mount : mountManager.getMounts()) {
                if (mount.isEnabled() && mount.getType() == MountType.SKILLS) {
                    scanMount(mount, result);
                }
            }
            Map<String, SkillRecord> names = new LinkedHashMap<>();
            Set<String> ambiguous = new HashSet<>();
            for (SkillRecord record : result.values()) {
                String name = record.descriptor.getName();
                if (names.putIfAbsent(name, record) != null) ambiguous.add(name);
            }
            for (String name : ambiguous) names.remove(name);
            shortNames = Collections.unmodifiableMap(names);
            skills = Collections.unmodifiableMap(result);
        } finally {
            refreshLock.unlock();
        }
    }

    /**
     * 全量刷新技能目录，不按挂载别名局部刷新。
     *
     * @param mountAlias 挂载别名；此实现不使用该参数
     */
    @Override
    public void refreshByMount(String mountAlias) {
        refresh();
    }

    /**
     * 统计当前允许访问的技能数量。
     *
     * @return 允许访问的技能数量
     */
    @Override
    public int getSkillCount() {
        return (int) getDescriptors().stream().filter(this::isAllowed).count();
    }

    /**
     * 获取全部已索引的技能描述，不进行权限过滤。
     *
     * @return 全部技能描述
     */
    @Override
    public Collection<SkillDescriptor> getDescriptors() {
        return skills.values().stream().map(record -> record.descriptor).collect(Collectors.toList());
    }

    /**
     * 按标识或唯一短名查找技能描述，不进行权限过滤。
     *
     * @param name 技能标识或短名
     * @return 技能描述；未找到时返回 null
     */
    @Override
    public SkillDescriptor getDescriptor(String name) {
        SkillRecord record = find(name);
        return record == null ? null : record.descriptor;
    }

    /**
     * 读取技能原文并生成包含文件清单的展示内容。
     *
     * @param name 技能标识或短名
     * @return 技能内容；未找到、不允许访问或读取失败时返回 null
     */
    @Override
    public SkillContent readContent(String name) {
        SkillRecord record = find(name);
        if (record == null || !isAllowed(record.descriptor)) return null;
        try (InputStream input = record.source.openRead(record.markerPath)) {
            String text = new String(readAll(input), StandardCharsets.UTF_8);
            String body = MarkdownUtil.resolve(Arrays.asList(text.split("\\R", -1))).getContent();
            return new SkillContent(record.descriptor, text, renderSkillXml(record, body));
        } catch (Throwable e) {
            // 读取/展示构建失败（含越界链接、权限不足等运行时异常）只返回空，不向调用方抛异常
            return null;
        }
    }

    /**
     * 检查技能是否已索引且未被禁用。
     *
     * @param descriptor 待检查的技能描述
     * @return 允许访问时为 true，否则为 false
     */
    @Override
    public boolean isAllowed(SkillDescriptor descriptor) {
        return descriptor != null && skills.containsKey(descriptor.getId())
                && !disallowSkills.contains(descriptor.getId());
    }

    /**
     * 按原始标识、补全挂载前缀的标识或唯一短名查找记录。
     *
     * @param name 技能标识或短名
     * @return 技能记录；未找到时返回 null
     */
    private SkillRecord find(String name) {
        if (name == null) return null;
        SkillRecord record = skills.get(name);
        if (record == null && !name.startsWith("@")) record = skills.get("@" + name);
        if (record == null) record = shortNames.get(name);
        return record;
    }

    /**
     * 扫描挂载中的技能标记文件并加入索引；来源不可用时跳过。
     *
     * @param mount 待扫描的挂载
     * @param result 接收技能记录的索引
     */
    private void scanMount(Mount mount, Map<String, SkillRecord> result) {
        MountSource source = mount.getSource();
        List<MountEntry> markers = new ArrayList<>();
        // 发现阶段是尽力而为：任何异常（越界符号链接/Junction、权限不足、来源故障）
        // 都不能向上冒泡，否则会让挂载注册、乃至整个工作区启动失败。
        try {
            markers.addAll(source.find("", FindOptions.builder()
                    .glob("**/SKILL.md").maxDepth(3).maxEntries(10000).filesOnly(true)
                    .skipDirectory(CatalogDirs.NAMES::contains).build()));
        } catch (Throwable e) {
            LOG.debug("Scan skill mount failed: {} (SKILL.md)", mount.getAlias(), e);
        }
        try {
            markers.addAll(source.find("", FindOptions.builder()
                    .glob("**/skill.md").maxDepth(3).maxEntries(10000).filesOnly(true)
                    .skipDirectory(CatalogDirs.NAMES::contains).build()));
        } catch (Throwable e) {
            LOG.debug("Scan skill mount failed: {} (skill.md)", mount.getAlias(), e);
        }

        Set<String> skillDirs = new HashSet<>();
        for (MountEntry marker : markers) {
            skillDirs.add(parentOf(marker.getPath()));
        }

        for (MountEntry marker : markers) {
            try {
                String markerPath = marker.getPath();
                String sourcePath = parentOf(markerPath);
                if (insideAnotherSkill(sourcePath, skillDirs)) {
                    // 技能目录里的 SKILL.md（如 examples/x/SKILL.md）是这个技能的资料，不是另一个技能（同 opencode：找到 SKILL.md 就不再往下）
                    LOG.debug("Skip nested skill marker: {}:{}", mount.getAlias(), markerPath);
                    continue;
                }
                String name = sourcePath.isEmpty() ? mount.getAlias().substring(1) : sourcePath;
                String id = mount.getAlias() + (sourcePath.isEmpty() ? "" : "/" + sourcePath);
                Markdown markdown = parseMarkdown(source, markerPath);
                boolean modelInvocable = frontmatterFlag(markdown.getMeta("disable-model-invocation")) != Boolean.TRUE;
                SkillDescriptor descriptor = new SkillDescriptor(id, name, markdown.getDescription(), markdown.getVersion(),
                        modelInvocable);
                result.putIfAbsent(id, new SkillRecord(descriptor, source, sourcePath, markerPath));
            } catch (Throwable e) {
                // 单个技能条目异常时跳过，不影响同一来源的其余技能
                LOG.debug("Skip invalid skill: {}:{}", mount.getAlias(), marker.getPath(), e);
            }
        }
    }

    /** 标记文件所在目录（挂载内相对路径，根目录为空串） */
    private static String parentOf(String markerPath) {
        int slash = markerPath.lastIndexOf('/');
        return slash < 0 ? "" : markerPath.substring(0, slash);
    }

    /** 目录是否在另一个技能目录之内（挂载根有标记文件时，整个挂载就是一个技能） */
    static boolean insideAnotherSkill(String dir, Set<String> skillDirs) {
        for (String other : skillDirs) {
            if (other.equals(dir)) {
                continue;
            }
            if (other.isEmpty() || dir.startsWith(other + "/")) {
                return true;
            }
        }
        return false;
    }

    /**
     * frontmatter 布尔值（同 opencode 与 deepseek-harness）：{@code true/yes/on/1} 为真，{@code false/no/off/0} 为假，
     * 不区分大小写；未设置或认不出时返回 null（按未设置处理）
     */
    @Nullable
    static Boolean frontmatterFlag(@Nullable ONode node) {
        if (node == null || node.isNull() || node.isUndefined()) {
            return null;
        }
        Object value = node.getValue();
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        String text = value == null ? "" : value.toString().trim().toLowerCase(Locale.ROOT);
        switch (text) {
            case "true":
            case "yes":
            case "on":
            case "1":
                return Boolean.TRUE;
            case "false":
            case "no":
            case "off":
            case "0":
                return Boolean.FALSE;
            default:
                return null;
        }
    }

    /**
     * 解析技能标记文件的 Markdown 元数据，失败时返回空元数据。
     *
     * @param source 技能来源
     * @param path 标记文件路径
     * @return 解析得到的 Markdown 元数据
     */
    private Markdown parseMarkdown(MountSource source, String path) {
        try (InputStream input = source.openRead(path)) {
            List<String> lines = Arrays.asList(new String(readAll(input), StandardCharsets.UTF_8).split("\\R", -1));
            return MarkdownUtil.resolve(lines, true);
        } catch (Throwable e) {
            return new Markdown();
        }
    }

    /**
     * 正文字符上限：超出部分从尾部截掉并标注（常见 SKILL.md 在 35KB 以内，这是防异常大文件的兜底）。
     */
    static final int MAX_BODY_CHARS = 100_000;

    /**
     * 文件清单取样条数（与 opencode 一致）：只给模型看技能带了哪些东西，其余用文件工具按需查看。
     */
    static final int SAMPLE_FILES = 10;

    /**
     * 将技能正文包装为模型看到的加载结果（格式对齐 opencode 的 {@code <skill_content>}）。
     *
     * <p>正文去掉 frontmatter；根目录写技能标识（逻辑路径，文件工具与 bash 都能用）；
     * 只有来源不能经 bash 访问时才加一句说明。</p>
     *
     * @param record 技能记录
     * @param body   技能正文（已去掉 frontmatter）
     * @return 展示文本
     * @throws IOException 枚举技能文件失败时抛出
     */
    private String renderSkillXml(SkillRecord record, String body) throws IOException {
        String name = record.descriptor.getName();
        boolean truncated = body.length() > MAX_BODY_CHARS;
        if (truncated) {
            body = body.substring(0, MAX_BODY_CHARS);
        }

        StringBuilder sb = new StringBuilder("<skill_content name=\"").append(escapeAttr(name)).append("\">\n");
        sb.append("# Skill: ").append(name).append("\n\n");
        sb.append(body).append("\n");
        if (truncated) {
            sb.append("[Skill content truncated]\n");
        }
        sb.append("\n");
        sb.append("Base directory for this skill: ").append(record.descriptor.getId()).append("\n");
        sb.append("Relative paths in this skill (e.g., scripts/, reference/) are relative to this base directory.\n");
        if (record.source.capabilities().isShellAccessible() == false
                && record.source.capabilities().isMaterializable() == false) {
            sb.append("Files of this skill can be read with file tools, but not from bash.\n");
        }
        List<String> files = listFiles(record);
        if (files.isEmpty() == false) {
            // 只有确实截断时才说是取样，免得模型以为还有没列出的文件
            if (files.size() > SAMPLE_FILES) {
                files = files.subList(0, SAMPLE_FILES);
                sb.append("Note: file list is sampled.\n");
            }
            sb.append("\n<skill_files>\n");
            for (String file : files) {
                sb.append("<file>").append(file).append("</file>\n");
            }
            sb.append("</skill_files>\n");
        }
        sb.append("</skill_content>");
        return sb.toString();
    }

    /** 转义 XML 属性值里的 {@code & < > "} */
    static String escapeAttr(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /**
     * 列出技能文件（逻辑路径，按路径排序），跳过标记文件及被排除的文件。
     *
     * @param record 技能记录
     * @return 文件的逻辑路径
     * @throws IOException 枚举技能文件失败时抛出
     */
    private List<String> listFiles(SkillRecord record) throws IOException {
        List<String> result = new ArrayList<>();
        final IgnoreRules rules = ignoreRules;
        // 遍历时就剪掉被排除的目录：事后再筛，node_modules 会先占满遍历名额
        for (MountEntry entry : record.source.find(record.sourcePath,
                FindOptions.builder().maxDepth(3).maxEntries(500).filesOnly(true)
                        .skipDirectory(name -> rules.isIgnored(name, true)).build())) {
            String relative = entry.getPath();
            if (!record.sourcePath.isEmpty() && relative.startsWith(record.sourcePath + "/")) {
                relative = relative.substring(record.sourcePath.length() + 1);
            }
            String name = entry.getName();
            if (name.equalsIgnoreCase("SKILL.md") || isIgnoredRelative(rules, relative)) continue;
            result.add(record.descriptor.getId() + "/" + relative);
        }
        Collections.sort(result);
        return result;
    }

    /**
     * 技能内相对路径是否忽略：任一路径段命中即忽略。
     *
     * <p>枚举的是文件，只看文件名会漏掉 {@code node_modules/x/index.js}、{@code .git/config}
     * 这类「目录应忽略」的条目，白白占掉清单名额。</p>
     */
    private static boolean isIgnoredRelative(IgnoreRules rules, String relative) {
        try {
            return rules.isIgnoredPath(Paths.get(relative));
        } catch (InvalidPathException e) {
            return true;
        }
    }

    /**
     * 将输入流中的全部数据读入字节数组。
     *
     * @param input 输入流
     * @return 输入流的全部字节
     * @throws IOException 读取失败时抛出
     */
    private static byte[] readAll(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) >= 0) output.write(buffer, 0, count);
        return output.toByteArray();
    }

    private static final class SkillRecord {
        final SkillDescriptor descriptor;
        final MountSource source;
        final String sourcePath;
        final String markerPath;

        /**
         * 保存技能描述、来源及其路径。
         *
         * @param descriptor 技能描述
         * @param source 技能来源
         * @param sourcePath 技能所在目录路径
         * @param markerPath 技能标记文件路径
         */
        SkillRecord(SkillDescriptor descriptor, MountSource source, String sourcePath, String markerPath) {
            this.descriptor = descriptor;
            this.source = source;
            this.sourcePath = sourcePath;
            this.markerPath = markerPath;
        }
    }
}
