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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link GitIgnoreRule} / {@link GitIgnoreFile} 语法测试（逐条对照 gitignore(5)）。
 */
public class GitIgnoreRuleTest {

    private static boolean file(String rule, String path) {
        return GitIgnoreRule.parse(rule).matches(path, false);
    }

    private static boolean dir(String rule, String path) {
        return GitIgnoreRule.parse(rule).matches(path, true);
    }

    @Test
    void blankCommentAndTrailingSpaces() {
        assertNull(GitIgnoreRule.parse(""));
        assertNull(GitIgnoreRule.parse("   "));
        assertNull(GitIgnoreRule.parse("# comment"));
        assertNull(GitIgnoreRule.parse("!"));
        assertNull(GitIgnoreRule.parse("/"));
        // \# 转义为字面 #
        assertTrue(file("\\#a", "#a"));
        // 行尾空格去掉；被转义的保留
        assertTrue(file("foo   ", "foo"));
        assertTrue(file("foo\\ ", "foo "));
        assertFalse(file("foo\\ ", "foo"));
        // CRLF
        assertTrue(file("foo\r", "foo"));
        // 前导空格有意义
        assertFalse(file(" foo", "foo"));
    }

    @Test
    void negationAndEscapedBang() {
        GitIgnoreRule neg = GitIgnoreRule.parse("!keep.log");
        assertTrue(neg.isNegated());
        assertTrue(neg.matches("keep.log", false));
        GitIgnoreRule lit = GitIgnoreRule.parse("\\!important");
        assertFalse(lit.isNegated());
        assertTrue(lit.matches("!important", false));
    }

    @Test
    void trailingSlashMatchesOnlyDirectories() {
        assertTrue(dir("build/", "build"));
        assertFalse(file("build/", "build"));
        assertTrue(dir("build/", "a/b/build"), "无中间斜杠：任意深度");
    }

    @Test
    void unanchoredMatchesNameAtAnyDepth() {
        assertTrue(file("*.log", "a.log"));
        assertTrue(file("*.log", "x/y/a.log"));
        assertTrue(file("foo", "x/foo"));
        assertFalse(file("foo", "x/foobar"));
    }

    @Test
    void slashAnchorsToGitignoreDirectory() {
        assertTrue(file("/foo", "foo"));
        assertFalse(file("/foo", "x/foo"));
        assertTrue(file("doc/frotz", "doc/frotz"));
        assertFalse(file("doc/frotz", "a/doc/frotz"), "中间有斜杠：相对所在目录锚定");
        assertTrue(dir("doc/frotz/", "doc/frotz"));
    }

    @Test
    void starAndQuestionDoNotCrossSlash() {
        assertTrue(file("a/*.txt", "a/x.txt"));
        assertFalse(file("a/*.txt", "a/b/x.txt"));
        assertTrue(file("a?c", "abc"));
        assertFalse(file("a/?", "a//"));
        assertFalse(file("x?y", "x/y"));
    }

    @Test
    void doubleStar() {
        // 开头 **/
        assertTrue(file("**/foo", "foo"));
        assertTrue(file("**/foo", "a/b/foo"));
        assertTrue(file("**/foo/bar", "x/foo/bar"));
        // 结尾 /**
        assertTrue(file("abc/**", "abc/x"));
        assertTrue(file("abc/**", "abc/x/y"));
        assertFalse(dir("abc/**", "abc"), "abc/** 不含 abc 本身");
        // 中间 /**/
        assertTrue(file("a/**/b", "a/b"));
        assertTrue(file("a/**/b", "a/x/b"));
        assertTrue(file("a/**/b", "a/x/y/b"));
        assertFalse(file("a/**/b", "a/xb"));
        // 其余连续星号等同 *
        assertTrue(file("foo**bar", "fooxbar"));
        assertFalse(file("a/x**/b", "a/x/y/b"));
        // 只有 ** ：一切
        assertTrue(file("**", "anything"));
    }

    @Test
    void bracketExpressions() {
        assertTrue(file("[ab].txt", "a.txt"));
        assertFalse(file("[ab].txt", "c.txt"));
        assertTrue(file("[!ab].txt", "c.txt"));
        assertTrue(file("[^ab].txt", "c.txt"));
        assertFalse(file("[!ab].txt", "a.txt"));
        assertTrue(file("file[0-9]", "file7"));
        assertFalse(file("file[0-9]", "filex"));
        assertTrue(file("[]]", "]"));
        assertTrue(file("[a-]", "-"));
        assertTrue(file("[[:digit:]]x", "3x"));
        // 方括号不匹配 /
        assertFalse(file("a[/]b", "a/b"));
        assertFalse(file("a[!x]b", "a/b"));
        // 未闭合：按字面
        assertTrue(file("a[b", "a[b"));
    }

    @Test
    void regexMetaCharactersAreLiteral() {
        assertTrue(file("a.b+c(d)$", "a.b+c(d)$"));
        assertFalse(file("a.b", "axb"));
        assertTrue(file("a\\*b", "a*b"));
        assertFalse(file("a\\*b", "axb"));
    }

    @Test
    void caseSensitive() {
        assertFalse(file("*.LOG", "a.log"));
    }

    @Test
    void lastMatchingRuleWinsWithinFile() {
        GitIgnoreFile f = GitIgnoreFile.parse("\uFEFF*.log\n!keep.log\n# c\n\nbuild/\r\n");
        assertEquals(3, f.size());
        assertEquals(Boolean.TRUE, f.match("a.log", false));
        assertEquals(Boolean.FALSE, f.match("keep.log", false), "取反规则命中即放行");
        assertEquals(Boolean.TRUE, f.match("build", true));
        assertNull(f.match("src", true), "无规则命中");

        GitIgnoreFile reorder = GitIgnoreFile.parse("!keep.log\n*.log\n");
        assertEquals(Boolean.TRUE, reorder.match("keep.log", false), "最后命中者生效");
        assertTrue(GitIgnoreFile.parse("").isEmpty());
        assertTrue(GitIgnoreFile.parse("# only comment\n\n").isEmpty());
    }
}
