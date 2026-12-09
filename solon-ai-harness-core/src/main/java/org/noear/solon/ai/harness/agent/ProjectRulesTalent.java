/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.noear.solon.ai.harness.agent;

import org.noear.solon.ai.agent.react.ReActInterceptor;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.talent.AbsTalent;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.i18n.HarnessI18n;
import org.noear.solon.ai.harness.i18n.HarnessI18nKeys;
import org.noear.solon.ai.i18n.AiI18n;
import org.noear.solon.ai.mount.source.MountEntry;
import org.noear.solon.ai.mount.source.MountSource;
import org.noear.solon.core.util.Assert;
import org.noear.solon.lang.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 项目规范才能（AGENTS.md 约定）：主代理与所有子代理共用。
 *
 * <p><b>为什么是才能</b>：才能指令追加在系统提示词模板（角色段）渲染之后，所以代理定义正文、引擎 systemPrompt、
 * {@code HarnessInput.systemPrompt} 任一整段替换角色段都不会把它丢掉，内容里的 {@code #{...}} 也原样保留。</p>
 *
 * <p><b>读取</b>：一律经工作区来源（{@link MountSource}）读取，不直接访问本地磁盘——工作区来源可以是本地目录，
 * 也可以是数据库等实现。文件名写死为 {@code AGENTS.md}（不读 CLAUDE.md——那是 Claude Code 的规范，不是本约定）。
 * 从本轮工作目录（{@code __cwd}）往上到工作区根，由近及远收集每一层；
 * 工作目录在工作区外时只读工作区根（以工作区为界，不读工作区之外的文件）。</p>
 *
 * <p><b>用户级规范</b>：项目各层的 AGENTS.md 是各工具共认的约定，引擎自己只读这些；用户级规范（如 {@code ~/.xxx/AGENTS.md}）
 * 的位置因产品而异，由宿主用 {@link ProjectRulesSource} 登记，排在项目各层之前。
 * 注入顺序：用户级 → 工作目录由近及远到工作区根。</p>
 *
 * <p><b>每次运行现读</b>：每次运行开始时读取并写进系统提示词（文件改了，下一次运行的系统提示词随之变化）；
 * 运行中途文件改了，由 {@link #getInterceptor() 拦截器}在推理前追加一条变更消息（不再适用 / 新增 / 有变化的整段原文）。</p>
 *
 * <p><b>子目录按需加载</b>：read 读文件、ls 列目录成功后，从文件所在目录（列目录时为该目录本身）
 * 往上找规范文件，直到本轮工作目录（不含，工作目录及以上已在系统提示词里）；以消息注入本次运行，按工作记忆里的注入记录去重，
 * 压缩后不可见了，再读到时会重新注入。</p>
 *
 * <p><b>篇幅</b>：单个文件最多读 512KB；一次注入（系统提示词里的一整段、子目录按需加载的一批）按注入顺序分配总预算
 * （缺省 {@link #DEFAULT_MAX_BYTES}，小于等于 0 为不限），超出部分截断，并提示模型用 read 读原文。</p>
 *
 * <p><b>读取缓存</b>：文件大小、修改时间没变且修改时间早于上次读取一段时间时只 stat 不重读内容
 * （拦截器每一步推理前都会重读）；刚改过的文件总是重读，避免时间精度不够时漏掉同大小的改动。</p>
 *
 * <p><b>健壮性</b>：读取出错时沿用上次读到的内容（只有条目确实不存在才去掉）；同一个文件经不同层（如软链接别名）到达时只收一次；
 * 判断工作目录是否在工作区内时按真实路径比较（与 cwdPolicy 一致）。</p>
 *
 * @author noear
 * @since 4.2.0
 */
public class ProjectRulesTalent extends AbsTalent {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectRulesTalent.class);

    /**
     * 才能名（出现在系统提示词的才能标题里，也是才能表的键）
     */
    public static final String NAME = "ProjectRules";

    /** 规范文件名：只认 AGENTS.md（不读 CLAUDE.md，它不是本约定的规范） */
    static final String FILE_NAME = "AGENTS.md";
    /** 单个文件的读取安全上限（字节） */
    static final int MAX_FILE_BYTES = 512 * 1024;
    /**
     * 一次注入的总预算缺省值（UTF-8 字节）
     *
     * @since 4.3.0
     */
    public static final int DEFAULT_MAX_BYTES = 64 * 1024;
    /** 读取缓存：修改时间早于读取时刻这么久才信任缓存（毫秒） */
    static final long STABLE_MS = 2000L;

    /** 注入消息的来源标记（metadata 的 source 值） */
    static final String MESSAGE_SOURCE = "project_rules";
    /** 注入消息 metadata：子目录规范的路径列表（去重账本） */
    static final String META_PATHS = "project_rules.paths";
    /** 注入消息 metadata：变更消息告知后的规范（各段原文） */
    static final String META_PARTS = "project_rules.parts";
    /** 本次运行写进系统提示词的规范（各段原文，记在本次提示词的属性上，拦截器据此判断运行中途是否有变化） */
    static final String ATTR_RUN_PARTS = "harness.projectRules.runParts";

    private final MountSource workspaceSource;
    private final String workspace;
    /** 用户级规范（排在项目各层之前） */
    private final List<ProjectRulesSource> userSources = new ArrayList<>();
    private final int maxBytes;
    private final ProjectRulesInterceptor interceptor = new ProjectRulesInterceptor(this);
    /** 每个文件上次读到的内容（读取出错时沿用；文件没变时直接用），键为展示路径 */
    private final Map<String, Cached> lastRead = new ConcurrentHashMap<>();

    /**
     * @param workspaceSource 工作区来源（为 null 时不读项目各层）
     * @param workspace       工作区根路径（用于解析本轮工作目录；为空时只读工作区根）
     */
    public ProjectRulesTalent(@Nullable MountSource workspaceSource, @Nullable String workspace) {
        this(workspaceSource, workspace, null, DEFAULT_MAX_BYTES);
    }

    /**
     * @param workspaceSource 工作区来源（为 null 时不读项目各层）
     * @param workspace       工作区根路径（用于解析本轮工作目录；为空时只读工作区根）
     * @param sources         宿主登记的用户级规范（可为 null）
     * @param maxBytes        一次注入的总预算（UTF-8 字节，小于等于 0 为不限）
     * @since 4.3.0
     */
    public ProjectRulesTalent(@Nullable MountSource workspaceSource, @Nullable String workspace,
                              @Nullable List<ProjectRulesSource> sources, int maxBytes) {
        this.workspaceSource = workspaceSource;
        this.workspace = workspace;
        this.maxBytes = maxBytes;
        if (sources != null) {
            for (ProjectRulesSource s : sources) {
                if (s != null) {
                    userSources.add(s);
                }
            }
        }
    }

    /**
     * 一次注入的总预算（UTF-8 字节，小于等于 0 为不限）
     *
     * @since 4.3.0
     */
    public int getMaxBytes() {
        return maxBytes;
    }

    /**
     * 宿主登记的用户级规范（只读）
     *
     * @since 4.3.0
     */
    public List<ProjectRulesSource> getSources() {
        return Collections.unmodifiableList(userSources);
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description(Prompt prompt) {
        return HarnessI18n.get(AiI18n.localeOf(prompt), HarnessI18nKeys.PROJECT_RULES_DESCRIPTION);
    }

    /**
     * 变更消息与子目录按需加载的拦截器（与本才能成对挂到代理上）
     */
    ReActInterceptor getInterceptor() {
        return interceptor;
    }

    /**
     * 本次运行写进系统提示词的规范（现读）。
     *
     * <p>有副作用：把本次各段原文记到 prompt 属性上（{@link #ATTR_RUN_PARTS}），供拦截器比较运行中途的变化——
     * 只应在代理真正运行时（激活才能）调用，不要用于预览系统提示词。</p>
     */
    @Override
    public String getInstruction(Prompt prompt) {
        List<Part> parts = load(prompt == null ? null : prompt.attrAs(HarnessEngine.ATTR_CWD));
        if (prompt != null) {
            prompt.attrPut(ATTR_RUN_PARTS, Part.toMaps(parts));
        }
        return parts.isEmpty() ? null : render(parts, AiI18n.localeOf(prompt));
    }

    // ---------------- 收集 ----------------

    /**
     * 按本轮工作目录收集规范：用户级 → 工作目录由近及远到工作区根（没有时返回空列表），按总预算截断。
     *
     * @param cwd 本轮工作目录（为空时按工作区根）
     */
    List<Part> load(@Nullable String cwd) {
        List<Part> parts = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        for (ProjectRulesSource s : userSources) {
            addFile(parts, seen, s.getSource(), s.getSourcePath(), s.getPath());
        }

        if (workspaceSource != null) {
            List<String> dirs = new ArrayList<>(relativeDirsOf(workspace, cwd));
            Collections.reverse(dirs);
            dirs.add("");
            for (String dir : dirs) {
                addFile(parts, seen, workspaceSource, dir + FILE_NAME, dir + FILE_NAME);
            }
        }

        return budget(parts, maxBytes);
    }

    /**
     * 子目录按需发现（不跳过任何路径），见 {@link #discover(String, String, boolean, Set)}
     */
    List<Part> discover(@Nullable String cwd, @Nullable String toolPath, boolean isDir) {
        return discover(cwd, toolPath, isDir, null);
    }

    /**
     * 子目录按需发现（read / ls 成功后调用）：从目标所在目录往上，直到本轮工作目录或工作区根（不含）。
     *
     * @param cwd      本轮工作目录（为空时按工作区根）
     * @param toolPath 工具参数里的路径（相对工作目录或绝对路径；逻辑路径 {@code @xxx} 不处理）
     * @param isDir    目标是否目录（ls 为 true：从该目录本身开始找）
     * @param injected 已注入过的规范路径（可为 null）：命中的直接跳过、不读取；本次发现的会加进去，
     *                 同一步里后续的 read / ls 不再重复读取
     * @return 由近及远的规范段（不含被读的文件本身、不含已注入过的；工作区外的目标返回空）
     */
    List<Part> discover(@Nullable String cwd, @Nullable String toolPath, boolean isDir, @Nullable Set<String> injected) {
        if (workspaceSource == null || Assert.isEmpty(workspace) || Assert.isEmpty(toolPath) || toolPath.startsWith("@")) {
            return Collections.emptyList();
        }

        try {
            Path root = realOf(Paths.get(workspace));
            Path base = Assert.isEmpty(cwd) ? root : realOf(Paths.get(cwd));
            Path target = realOf(base.resolve(toolPath));
            if (target.startsWith(root) == false) {
                return Collections.emptyList();
            }
            String targetRel = slash(root.relativize(target).toString());

            List<Part> parts = new ArrayList<>();
            Set<String> seen = new HashSet<>();

            for (Path dir = isDir ? target : target.getParent();
                 dir != null && dir.startsWith(root) && dir.equals(root) == false;
                 dir = dir.getParent()) {
                if (base.startsWith(dir)) {
                    break; // 工作目录及其上层已在系统提示词里
                }

                String path = slash(root.relativize(dir).toString()) + "/" + FILE_NAME;
                if (path.equals(targetRel)) {
                    continue; // 被读的就是它：模型已经看到，不再注入
                }
                if (injected != null && injected.contains(path)) {
                    seen.add(identityOf(workspaceSource, path, path)); // 已注入过：不读取；仍记下身份，经软链接别名到达的同一文件也跳过
                    continue;
                }
                addFile(parts, seen, workspaceSource, path, path);
            }

            if (injected != null) {
                for (Part part : parts) {
                    injected.add(part.getPath());
                }
            }
            return budget(parts, maxBytes);
        } catch (Throwable e) {
            return Collections.emptyList(); // 发现失败不影响工具本身
        }
    }

    /**
     * 读一个文件并收入（已由前面的层收过、或不存在时跳过）
     *
     * @param source     文件所在来源
     * @param sourcePath 在来源内的路径
     * @param key        展示路径（也是缓存与去重的键）
     */
    private void addFile(List<Part> parts, Set<String> seen, MountSource source, String sourcePath, String key) {
        String id = identityOf(source, sourcePath, key);
        if (seen.contains(id)) {
            return;
        }

        Part part = read(source, sourcePath, key);
        if (part != null) {
            seen.add(id);
            parts.add(part);
        }
    }

    /**
     * 文件身份（用于去重）：本地来源按真实路径（软链接别名、用户级与工作区恰是同一文件时都能认出来）；
     * 非本地来源按展示路径。
     */
    private static String identityOf(MountSource source, String sourcePath, String key) {
        try {
            Optional<Path> local = source.getLocalPath(sourcePath);
            if (local.isPresent()) {
                return "f:" + realOf(local.get());
            }
        } catch (Throwable ignore) {
            // 退回按展示路径
        }
        return "w:" + key;
    }

    /**
     * 按注入顺序分配总预算：放得下的原样保留，放不下的截断（预算用完后的段只留来源行与读原文的提示）。
     *
     * @param maxBytes 总预算（UTF-8 字节，小于等于 0 为不限）
     */
    static List<Part> budget(List<Part> parts, int maxBytes) {
        if (maxBytes <= 0 || parts.isEmpty()) {
            return parts;
        }

        List<Part> out = new ArrayList<>(parts.size());
        int remaining = maxBytes;
        for (Part part : parts) {
            int bytes = utf8Length(part.content);
            if (bytes <= remaining) {
                out.add(part);
                remaining -= bytes;
            } else {
                out.add(new Part(part.path, utf8Head(part.content, remaining), true));
                remaining = 0;
            }
        }
        return out;
    }

    private static int utf8Length(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            n += utf8Bytes(cp);
            i += Character.charCount(cp);
        }
        return n;
    }

    /** 按 UTF-8 字节数取开头一段（不切开字符） */
    private static String utf8Head(String s, int maxBytes) {
        int bytes = 0;
        int i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            int n = utf8Bytes(cp);
            if (bytes + n > maxBytes) {
                break;
            }
            bytes += n;
            i += Character.charCount(cp);
        }
        return s.substring(0, i);
    }

    private static int utf8Bytes(int cp) {
        return cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
    }

    // ---------------- 渲染 ----------------

    /**
     * 渲染为一段指令（每段「来源行 + 内容」，段间空一行；读取时截断的段带上用 read 读原文的提示）
     */
    static String render(List<Part> parts, @Nullable Locale locale) {
        StringBuilder buf = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            Part part = parts.get(i);
            if (i > 0) {
                buf.append("\n\n");
            }
            buf.append(HarnessI18n.fmt(locale, HarnessI18nKeys.PROJECT_RULES_SOURCE, "path", part.path));
            if (part.content.isEmpty() == false) {
                buf.append('\n').append(part.content);
            }
            if (part.truncated) {
                buf.append("\n\n").append(HarnessI18n.fmt(locale, HarnessI18nKeys.PROJECT_RULES_TRUNCATED, "path", part.path));
            }
        }
        return buf.toString();
    }

    /**
     * 变更消息（顺序：先列不再适用的，再列新增的，最后是有变化的；新增与有变化的给整段原文）
     *
     * @return 没有可见变化时返回 null
     */
    static @Nullable String renderUpdate(List<Part> previous, List<Part> current, @Nullable Locale locale) {
        if (current.isEmpty()) {
            return previous.isEmpty() ? null : HarnessI18n.get(locale, HarnessI18nKeys.PROJECT_RULES_UPDATE_ALL_REMOVED);
        }

        Map<String, Part> before = byPath(previous);
        Map<String, Part> after = byPath(current);
        List<String> out = new ArrayList<>();

        for (Part part : previous) {
            if (after.containsKey(part.path) == false) {
                out.add(HarnessI18n.fmt(locale, HarnessI18nKeys.PROJECT_RULES_UPDATE_REMOVED, "path", part.path));
            }
        }
        for (Part part : current) {
            Part old = before.get(part.path);
            if (old == null) {
                out.add(HarnessI18n.get(locale, HarnessI18nKeys.PROJECT_RULES_UPDATE_ADDED) + "\n"
                        + render(Collections.singletonList(part), locale));
            }
        }
        for (Part part : current) {
            Part old = before.get(part.path);
            if (old != null && old.equals(part) == false) {
                out.add(HarnessI18n.get(locale, HarnessI18nKeys.PROJECT_RULES_UPDATE_CHANGED) + "\n"
                        + render(Collections.singletonList(part), locale));
            }
        }

        return out.isEmpty() ? null : String.join("\n\n", out);
    }

    private static Map<String, Part> byPath(List<Part> parts) {
        Map<String, Part> map = new LinkedHashMap<>();
        for (Part part : parts) {
            map.put(part.path, part);
        }
        return map;
    }

    // ---------------- 路径 ----------------

    /**
     * 本轮工作目录相对工作区根的各层目录（如 {@code a/b} → {@code ["a/", "a/b/"]}）；不在工作区内或就是根时为空。
     * 两边都按真实路径比较：软链接别名不会漏层，工作区内指向外部的软链接目录视为工作区外。
     */
    static List<String> relativeDirsOf(@Nullable String workspace, @Nullable String cwd) {
        if (Assert.isEmpty(workspace) || Assert.isEmpty(cwd)) {
            return Collections.emptyList();
        }

        try {
            Path root = realOf(Paths.get(workspace));
            Path dir = realOf(Paths.get(cwd));
            if (dir.startsWith(root) == false || dir.equals(root)) {
                return Collections.emptyList();
            }

            List<String> dirs = new ArrayList<>();
            StringBuilder prefix = new StringBuilder();
            for (Path seg : root.relativize(dir)) {
                prefix.append(seg.toString()).append('/');
                dirs.add(prefix.toString());
            }
            return dirs;
        } catch (Throwable e) {
            return Collections.emptyList();
        }
    }

    /**
     * 真实路径（与 cwdPolicy 的判定一致：先规范化防 {@code ../}，存在时解析软链接，兼容 {@code /tmp → /private/tmp}）；
     * 不存在时取最近一个存在的祖先目录的真实路径再拼上剩余部分，避免一边解析、一边未解析导致前缀对不上。
     */
    static Path realOf(Path path) {
        Path p = path.toAbsolutePath().normalize();
        Path ancestor = p;
        while (ancestor != null && Files.exists(ancestor) == false) {
            ancestor = ancestor.getParent();
        }
        if (ancestor == null) {
            return p;
        }
        try {
            return ancestor.toRealPath().resolve(ancestor.relativize(p)).normalize();
        } catch (IOException | RuntimeException e) {
            return p;
        }
    }

    private static String slash(String path) {
        return path.replace('\\', '/');
    }

    // ---------------- 读取 ----------------

    /**
     * 读取一个文件：条目不存在、是目录或内容为空时返回 null；读取出错时沿用上次读到的内容（来源抖动不该让规范消失），
     * 没有上次内容才返回 null。文件没变（见 {@link Cached#isFreshFor}）时只 stat 不重读。
     *
     * @param key 展示路径（缓存键，也是返回段的路径）
     */
    private @Nullable Part read(MountSource source, String sourcePath, String key) {
        try {
            MountEntry entry = source.stat(sourcePath);
            if (entry == null || entry.isDirectory()) {
                lastRead.remove(key);
                return null;
            }

            Cached cached = lastRead.get(key);
            if (cached != null && cached.isFreshFor(entry)) {
                return cached.part;
            }

            long readAt = System.currentTimeMillis();
            Part part = readLimited(source, sourcePath, MAX_FILE_BYTES);
            if (part != null && key.equals(part.path) == false) {
                part = new Part(key, part.content, part.truncated);
            }
            lastRead.put(key, new Cached(part, entry, readAt));
            return part;
        } catch (Throwable e) {
            Cached last = lastRead.get(key);
            Part lastPart = last == null ? null : last.part;
            LOG.warn("Project rules load failed{}: path={}, error={}", lastPart == null ? "" : ", keep last content", key, e.getMessage());
            return lastPart;
        }
    }

    /**
     * 上次读到的内容与当时的文件状态
     */
    private static final class Cached {
        final @Nullable Part part;
        final long size;
        final @Nullable Instant lastModified;
        final @Nullable String version;
        final long readAt;

        Cached(@Nullable Part part, MountEntry entry, long readAt) {
            this.part = part;
            this.size = entry.getSize();
            this.lastModified = entry.getLastModified();
            this.version = entry.getVersion();
            this.readAt = readAt;
        }

        /**
         * 文件没变：大小、修改时间、版本都相同，且读取时修改时间已早于读取时刻 {@link #STABLE_MS}
         * （刚改过的文件不信缓存：文件系统的时间精度可能分辨不出紧接着的同大小改动）。
         * 取不到修改时间时总是重读。
         */
        boolean isFreshFor(MountEntry entry) {
            if (lastModified == null || entry.getLastModified() == null) {
                return false;
            }
            return size == entry.getSize()
                    && lastModified.equals(entry.getLastModified())
                    && Objects.equals(version, entry.getVersion())
                    && lastModified.toEpochMilli() + STABLE_MS < readAt;
        }
    }

    /**
     * 按 UTF-8 读取最多 {@code limit} 字节（截断处被切开的多字节字符丢掉），去掉 BOM 与首尾空白；内容为空时返回 null。
     */
    static @Nullable Part readLimited(MountSource source, String path, int limit) throws IOException {
        byte[] bytes;
        boolean truncated = false;

        try (InputStream in = source.openRead(path)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream(Math.min(limit, 8192));
            byte[] chunk = new byte[8192];
            int remaining = limit;
            while (remaining > 0) {
                int n = in.read(chunk, 0, Math.min(chunk.length, remaining));
                if (n < 0) {
                    break;
                }
                buf.write(chunk, 0, n);
                remaining -= n;
            }
            if (remaining == 0 && in.read() >= 0) {
                truncated = true;
            }
            bytes = buf.toByteArray();
        }

        String content = new String(bytes, StandardCharsets.UTF_8);
        if (truncated) {
            // 截断处切开的多字节字符解码为替换符，去掉
            int end = content.length();
            while (end > 0 && content.charAt(end - 1) == '\uFFFD') {
                end--;
            }
            content = content.substring(0, end);
        }
        if (content.length() > 0 && content.charAt(0) == '\uFEFF') {
            content = content.substring(1);
        }
        content = content.trim();

        return content.isEmpty() ? null : new Part(path, content, truncated);
    }

    /**
     * 一段规范（只读；包内使用）
     */
    static final class Part {
        private final String path;
        private final String content;
        private final boolean truncated;

        Part(String path, String content, boolean truncated) {
            this.path = Objects.requireNonNull(path);
            this.content = Objects.requireNonNull(content);
            this.truncated = truncated;
        }

        /**
         * 工作区内的相对路径
         */
        String getPath() {
            return path;
        }

        String getContent() {
            return content;
        }

        /**
         * 读取时是否因文件过大而只读了开头一段
         */
        boolean isTruncated() {
            return truncated;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if ((o instanceof Part) == false) {
                return false;
            }
            Part that = (Part) o;
            return truncated == that.truncated && path.equals(that.path) && content.equals(that.content);
        }

        @Override
        public int hashCode() {
            return Objects.hash(path, content, truncated);
        }

        /** 转为可序列化的形式（记在提示词属性与消息 metadata 上） */
        static List<Map<String, Object>> toMaps(List<Part> parts) {
            List<Map<String, Object>> list = new ArrayList<>();
            for (Part part : parts) {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("path", part.path);
                map.put("content", part.content);
                if (part.truncated) {
                    map.put("truncated", true);
                }
                list.add(map);
            }
            return list;
        }

        /** {@link #toMaps} 的逆操作（形式不对时返回 null） */
        static @Nullable List<Part> fromMaps(@Nullable Object obj) {
            if ((obj instanceof List) == false) {
                return null;
            }
            List<Part> parts = new ArrayList<>();
            for (Object item : (List<?>) obj) {
                if ((item instanceof Map) == false) {
                    return null;
                }
                Map<?, ?> map = (Map<?, ?>) item;
                Object path = map.get("path");
                Object content = map.get("content");
                if ((path instanceof String) == false || (content instanceof String) == false) {
                    return null;
                }
                parts.add(new Part((String) path, (String) content, Boolean.TRUE.equals(map.get("truncated"))));
            }
            return parts;
        }
    }
}
