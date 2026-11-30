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
package features.ai.talents.lucene;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.talents.lucene.LuceneTalent;
import org.noear.solon.ai.ignore.IgnoreRules;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * LuceneTalent 单测 (Java 8 兼容版)
 */
class LuceneTalentTest {

    @TempDir
    Path tempDir;

    private LuceneTalent luceneTalent;

    @BeforeEach
    void setUp() throws IOException {
        // 在临时目录中准备测试文件
        Path src = tempDir.resolve("src");
        Files.createDirectories(src);

        // 1. 正常的 Java 文件 (Java 8 使用 Files.write)
        String javaContent = "package com.test; \n public class UserService { \n public void login() { } \n }";
        Files.write(src.resolve("UserService.java"), javaContent.getBytes(StandardCharsets.UTF_8));

        // 2. 配置文件
        String xmlContent = "<config><timeout>3000</timeout></config>";
        Files.write(src.resolve("config.xml"), xmlContent.getBytes(StandardCharsets.UTF_8));

        // 3. 应该被忽略的目录
        Path gitDir = tempDir.resolve(".git");
        Files.createDirectories(gitDir);
        Files.write(gitDir.resolve("config"), "ignore this file".getBytes(StandardCharsets.UTF_8));

        // 4. 不在后缀列表中的文件
        Files.write(tempDir.resolve("image.png"), "fake binary data".getBytes(StandardCharsets.UTF_8));

        luceneTalent = new LuceneTalent(tempDir.toString());
    }

    @Test
    void testRefreshSearchIndexAndSearch() {
        // 执行索引刷新
        String refreshResult = luceneTalent.refreshSearchIndex(null);
        assertTrue(refreshResult.contains("索引刷新成功"), "索引刷新应成功");

        // 测试搜索存在的代码片段
        String searchResult = luceneTalent.full_text_search("login", null);
        assertTrue(searchResult.contains("UserService.java"), "应能搜索到 UserService 类");
        assertTrue(searchResult.contains("public void login"), "搜索结果预览应包含关键字内容");

        // 测试搜索配置文件
        String xmlResult = luceneTalent.full_text_search("timeout", null);
        assertTrue(xmlResult.contains("config.xml"), "应能搜索到 XML 配置文件内容");
    }

    @Test
    void testIgnoreLogic() {
        luceneTalent.refreshSearchIndex(null);

        // 搜索 .git 目录下的内容，理应搜索不到
        String result = luceneTalent.full_text_search("ignore", null);
        assertTrue(result.contains("未找到匹配内容"), "不应索引被忽略的目录内容");
    }

    @Test
    void defaultRulesSkipHeavyDirsIncludingSingleton() throws IOException {
        // 框架默认表只有版本库目录，组件未注入规则时自带兜底名单跳过依赖目录（无 .gitignore 的项目）
        Path pkg = Files.createDirectories(tempDir.resolve("node_modules/pkg"));
        Files.write(pkg.resolve("index.js"), "zzheavyneedle".getBytes(StandardCharsets.UTF_8));

        luceneTalent.refreshSearchIndex(null);
        assertTrue(luceneTalent.full_text_search("zzheavyneedle", null).contains("未找到匹配内容"));

        // 单例同样生效：兜底名单必须在单例构造前完成初始化
        LuceneTalent singleton = LuceneTalent.getInstance();
        singleton.refreshSearchIndex(tempDir.toString());
        assertTrue(singleton.full_text_search("zzheavyneedle", tempDir.toString()).contains("未找到匹配内容"));
    }

    @Test
    void testExtensionFilter() {
        luceneTalent.refreshSearchIndex(null);

        // 搜索 .png 内容（默认不支持），理应搜索不到
        String result = luceneTalent.full_text_search("binary", null);
        assertTrue(result.contains("未找到匹配内容"), "不应索引未定义的后缀名文件");
    }

    @Test
    void testCustomConfiguration() throws IOException {
        // 自定义配置：仅支持 .png，不忽略任何目录
        luceneTalent.searchableExtensions(Arrays.asList("png"))
                .ignoreRules(IgnoreRules.none());

        luceneTalent.refreshSearchIndex(null);

        // 现在应该能搜到图片文件的内容了
        String result = luceneTalent.full_text_search("binary", null);
        assertTrue(result.contains("image.png"), "自定义后缀配置应生效");
    }

    @Test
    void testSpecialCharacters() {
        luceneTalent.refreshSearchIndex(null);

        // 验证 QueryParser.escape 是否生效
        // 括号、空格等特殊字符不应导致解析器抛出异常
        assertDoesNotThrow(() -> {
            String result = luceneTalent.full_text_search("public void login()", null);
            assertNotNull(result);
        });
    }

    @Test
    void testEmptyDirectory(@TempDir Path emptyDir) {
        LuceneTalent emptyTalent = new LuceneTalent(emptyDir.toString());
        emptyTalent.refreshSearchIndex(null);
        String result = emptyTalent.full_text_search("anything", null);
        assertTrue(result.contains("未找到匹配内容"), "空目录搜索应优雅处理");
    }
}