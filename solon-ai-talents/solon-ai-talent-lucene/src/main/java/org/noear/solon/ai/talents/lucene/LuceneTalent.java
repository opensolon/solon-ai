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
package org.noear.solon.ai.talents.lucene;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.*;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.noear.solon.ai.annotation.ToolMapping;
import org.noear.solon.ai.chat.talent.AbsTalent;
import org.noear.solon.ai.ignore.GitIgnoreMatcher;
import org.noear.solon.ai.ignore.IgnoreRules;
import org.noear.solon.annotation.Param;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 基于 Lucene 的代码搜索工具包 (Indexing & Semantic Search)
 *
 * @author noear
 * @since 3.9.1
 */
public class LuceneTalent extends AbsTalent {
    private static final Logger LOG = LoggerFactory.getLogger(LuceneTalent.class);
    /**
     * 未注入规则时的兜底排除名：依赖、构建输出、运行时缓存。
     *
     * <p>索引成本高，而框架默认表只有版本库目录，不叠加一份的话，没有 {@code .gitignore}
     * 的项目会去索引 {@code node_modules} 等目录。属于本组件的内部选择，不导出成公共 API。</p>
     *
     * <p>必须声明在 {@link #instance} 之前：静态字段按书写顺序初始化，放在后面时单例构造会读到 null。</p>
     */
    private static final List<String> HEAVY_DIRS = Arrays.asList(
            // 依赖目录
            "node_modules", ".pnpm-store", ".yarn", "vendor", ".venv", "venv",
            // 构建输出
            "target", "build", "dist", "coverage", ".next", ".turbo", ".gradle",
            // 运行时缓存
            "__pycache__", ".pytest_cache"
    );

    private static final LuceneTalent instance = new LuceneTalent();

    public static LuceneTalent getInstance() {
        return instance;
    }

    private final Directory indexDirectory;
    private final Analyzer analyzer;
    private final String workDir;

    public LuceneTalent() {
        this(null);
    }

    public LuceneTalent(String workDir) {
        this.workDir = workDir;
        this.indexDirectory = new ByteBuffersDirectory();
        this.analyzer = new StandardAnalyzer();
    }



    // 忽略规则：统一由 IgnoreRules 承载，由应用侧传入（整体替换）。
    // 未传入时：官方默认 + 本组件自带的常见重目录
    private volatile IgnoreRules ignoreRules = IgnoreRules.defaults().ignore(HEAVY_DIRS);

    // 可配置的可搜索后缀名
    private Set<String> searchableExtensions = new HashSet<>(Arrays.asList(
            "java", "xml", "js", "ts", "md", "properties", "sql", "txt", "html", "json", "yml", "yaml", "sh", "bat"
    ));

    /**
     * 设置忽略规则（整体替换）。传入引擎的 {@code getIgnoreRules()} 会整体覆盖本组件的兜底名单，
     * 如需跳过依赖与构建输出，请自行追加（如 {@code rules.ignore(Arrays.asList("node_modules"))}）。
     */
    public LuceneTalent ignoreRules(IgnoreRules rules) {
        if (rules != null) this.ignoreRules = rules;
        return this;
    }

    /**
     * 设置允许索引的文件后缀 (不带点)
     */
    public LuceneTalent searchableExtensions(Collection<String> exts) {
        if (exts != null) {
            this.searchableExtensions = exts.stream()
                    .map(String::toLowerCase)
                    .collect(Collectors.toSet());
        }
        return this;
    }

    protected Path getWorkPath(String __cwd) {
        String path = (__cwd != null) ? __cwd : workDir;
        if (path == null) throw new IllegalStateException("Working directory is not set.");
        return Paths.get(path).toAbsolutePath().normalize();
    }


    @ToolMapping(name = "full_text_search", description = "在工作区内中进行本地全文检索（支持代码、配置、文档等文本文件）。")
    public String full_text_search(@Param(value = "query", description = "搜索关键字或短语") String query,
                                   String __cwd) {
        Path workPath = getWorkPath(__cwd);

        try {
            if (!DirectoryReader.indexExists(indexDirectory)) {
                //如果还没有，尝试刷新
                refreshSearchIndex(__cwd);
            }

            if (!DirectoryReader.indexExists(indexDirectory)) {
                return "本地索引尚未建立。请先执行 refresh_search_index 工具以初始化搜索环境。";
            }
        } catch (IOException e) {
            return "检查索引状态失败: " + e.getMessage();
        }

        try (IndexReader reader = DirectoryReader.open(indexDirectory)) {
            IndexSearcher searcher = new IndexSearcher(reader);
            QueryParser parser = new QueryParser("content", analyzer);
            // 对输入进行转义，防止特殊符号导致 Lucene 解析报错
            Query q = parser.parse(QueryParser.escape(query));

            TopDocs docs = searcher.search(q, 20);
            if (docs.totalHits.value == 0) return "未找到匹配内容。";

            StringBuilder sb = new StringBuilder();
            sb.append("找到 ").append(docs.totalHits.value).append(" 个结果 (按相关性排序)：\n\n");

            for (ScoreDoc sd : docs.scoreDocs) {
                Document d = searcher.doc(sd.doc);
                String content = d.get("content");
                String path = d.get("path");

                // 1. 获取相关性评分 (归一化处理以便于阅读)
                float score = sd.score;

                // 2. 搜索关键词位置并计算行号
                int idx = content.toLowerCase().indexOf(query.toLowerCase());
                int lineNum = 1;
                if (idx != -1) {
                    // 计算行号：统计关键词之前的换行符数量
                    for (int i = 0; i < idx; i++) {
                        if (content.charAt(i) == '\n') lineNum++;
                    }
                }

                // 3. 格式化输出：[得分] 路径 : 行号
                sb.append(String.format("Path: %s (Score: %.2f, Line: ~%d)\n", path, score, lineNum));

                // 4. 预览逻辑
                if (idx != -1) {
                    int start = Math.max(0, idx - 60);
                    int end = Math.min(content.length(), idx + 120);
                    String preview = content.substring(start, end).replace("\n", " ").trim();
                    sb.append("   预览: ...").append(preview).append("...\n");
                } else {
                    // 保底预览：显示文件开头
                    String head = content.substring(0, Math.min(content.length(), 120)).replace("\n", " ").trim();
                    sb.append("   预览: ").append(head).append("...\n");
                }
                sb.append("\n");
            }
            return sb.toString();
        } catch (Throwable e) {
            LOG.error("Full text search error", e);
            return "搜索失败: " + e.getMessage();
        }
    }

    @ToolMapping(name = "refresh_search_index", description = "刷新工作区内的本地全文索引。")
    public String refreshSearchIndex(String __cwd) {
        Path workPath = getWorkPath(__cwd);

        long start = System.currentTimeMillis();
        IndexWriterConfig config = new IndexWriterConfig(analyzer);
        config.setOpenMode(IndexWriterConfig.OpenMode.CREATE); // 重新构建索引

        // 使用数组或 AtomicInteger 来绕过匿名内部类的变量捕获限制
        int[] stats = {0};

        // 遵守 .gitignore（由排除规则的开关决定）：被忽略的文件不入索引
        final GitIgnoreMatcher gitignore = ignoreRules.gitignoreMatcher(workPath);

        try (IndexWriter writer = new IndexWriter(indexDirectory, config)) {
            Files.walkFileTree(workPath, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    // 排除忽略目录（工作区根本身不判：根目录可能恰好以点开头，如 ~/.config）
                    if (!dir.equals(workPath) && (ignoreRules.isIgnored(dir.getFileName().toString(), true)
                            || gitignore.isIgnored(dir, true))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    String name = file.getFileName().toString().toLowerCase();
                    int lastDot = name.lastIndexOf('.');
                    String ext = (lastDot == -1) ? "" : name.substring(lastDot + 1);

                    // 先按后缀筛（最便宜），再看名字规则（点号隐藏、固定忽略）与 .gitignore
                    if (searchableExtensions.contains(ext)
                            && !ignoreRules.isIgnored(file.getFileName().toString(), false)
                            && !gitignore.isIgnored(file, false)) {
                        try {
                            byte[] bytes = Files.readAllBytes(file);
                            String content = new String(bytes, StandardCharsets.UTF_8);

                            Document doc = new Document();
                            // StringField 不分词，用于路径存储
                            doc.add(new StringField("path", workPath.relativize(file).toString().replace("\\", "/"), Field.Store.YES));
                            // TextField 会分词，用于全文搜索
                            doc.add(new TextField("content", content, Field.Store.YES));

                            writer.addDocument(doc);
                            stats[0]++; // 计数增加
                        } catch (Throwable e) {
                            LOG.warn("Failed to index file: " + file, e);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
            });

            writer.commit();
            long duration = System.currentTimeMillis() - start;

            // 返回更具象的信息，喂给 Agent 的“确定性”
            return String.format("本地索引刷新成功！已扫描并收录 %d 个文件，耗时 %dms。", stats[0], duration);

        } catch (IOException e) {
            LOG.error("Refresh search index failed", e);
            return "刷新索引失败: " + e.getMessage();
        }
    }
}