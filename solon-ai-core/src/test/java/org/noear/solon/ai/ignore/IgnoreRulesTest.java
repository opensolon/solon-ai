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

import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link IgnoreRules} 语义测试。
 *
 * <p>本类是排除规则的唯一来源，被终端工具、代码清单、技能采样、文件面板与文件监听共用，
 * 因此这里锁死四件事：默认表内容（只有版本库目录）、放行/追加的差异语义、
 * 强制项优先级、名称规范化。</p>
 */
public class IgnoreRulesTest {

    @Test
    void defaultsOnlyCoverVersionControlDirs() {
        IgnoreRules rules = IgnoreRules.defaults();

        assertEquals(new HashSet<>(Arrays.asList(".git", ".svn", ".hg", ".jj")), IgnoreRules.defaultIgnoredNames(),
                "框架默认表只收录版本库目录");
        for (String name : IgnoreRules.defaultIgnoredNames()) {
            assertTrue(rules.isIgnored(name, true), name + " 必须默认排除");
        }
        // 依赖与构建输出交给 .gitignore；默认规则不再按名字排除
        for (String name : Arrays.asList("node_modules", "vendor", "target", "build", "dist", "coverage")) {
            assertFalse(rules.isIgnored(name, true), name + " 不在框架默认表里");
        }
        assertFalse(rules.isIgnored("src", true));
        assertFalse(rules.isIgnored("README.md", true));
        // 默认规则下点号名一律隐藏（文件面板/代码清单依赖它）
        assertTrue(rules.isIgnored(".env", true));
    }

    @Test
    void ignoreListOnlyAppliesToDirectories() {
        IgnoreRules rules = IgnoreRules.defaults().ignore(Collections.singletonList("build"));

        assertTrue(rules.isIgnored("build", true), "同名目录排除");
        assertFalse(rules.isIgnored("build", false), "名为 build 的文件（构建脚本）不排除");
        assertTrue(rules.isIgnored(".env", false), "点号隐藏对文件也生效");
        IgnoreRules fixed = rules.alwaysIgnored(Collections.singletonList("secret"));
        assertTrue(fixed.isIgnored("secret", false), "固定忽略对文件也生效");

        // 路径：中间段是目录；末段类型未知，两种判法都忽略才算忽略（宁可多推一个事件）
        assertFalse(rules.isIgnoredPath(Paths.get("build")));
        assertTrue(rules.isIgnoredPath(Paths.get("build/a.txt")));
        assertTrue(rules.isIgnoredPath(Paths.get("src/.env")));
        assertTrue(fixed.isIgnoredPath(Paths.get("secret")));
    }

    @Test
    void frameworkDefaultsDoNotKnowHostProductDirs() {
        // 框架不知道宿主产品自己的目录名，也不替用户决定隐藏它们。
        // 注意不能用 isIgnored 断言：默认规则下点号名一律隐藏，断言的是「不在排除表里」。
        IgnoreRules rules = IgnoreRules.defaults();

        assertFalse(rules.getIgnoredNames().contains(".soloncode"), "框架不应内置宿主状态目录");
        assertFalse(rules.getIgnoredNames().contains(".claude"));
        assertFalse(rules.getIgnoredNames().contains(".opencode"));
        assertTrue(rules.getIgnoredNames().contains(".git"));

        // 应用层要隐藏时由自己注进去（而不是框架预设）
        IgnoreRules host = rules.ignore(Arrays.asList(".claude"));
        assertTrue(host.isIgnored(".claude", true), "应用层注入后生效");
    }

    @Test
    void unignoreReleasesNameAndExemptsDotHiding() {
        IgnoreRules rules = IgnoreRules.defaults().ignore(Arrays.asList("node_modules", ".venv"))
                .unignore(Arrays.asList(".venv", "node_modules"));

        assertFalse(rules.isIgnored(".venv", true), "放行后不再排除（也不被点号隐藏拦下）");
        assertFalse(rules.isIgnored(".venv", false));
        assertFalse(rules.isIgnored("node_modules", true), "放行后不再排除");
        assertTrue(rules.isIgnored(".git", true), "未放行的默认项保持不变");
        assertTrue(rules.isIgnored(".env", true), "未放行的点号名仍然隐藏");
        // 放行不等于固定可见：不影响 .gitignore（只有固定可见才压过 .gitignore）
        assertFalse(rules.getAlwaysVisible().contains(".venv"));
        // 放行后再追加：追加生效
        assertTrue(rules.ignore(Collections.singletonList(".venv")).isIgnored(".venv", true));
    }

    @Test
    void ignoreAddsOnTopOfDefaults() {
        IgnoreRules rules = IgnoreRules.defaults().ignore(Collections.singletonList("out"));

        assertTrue(rules.isIgnored("out", true), "追加项生效");
        assertTrue(rules.isIgnored(".git", true), "默认项不因追加而丢失");
        assertEquals(IgnoreRules.defaultIgnoredNames().size() + 1, rules.getIgnoredNames().size());
    }

    @Test
    void alwaysIgnoredOutranksUnignore() {
        // 安全边界：应用层放行也要无效（自身状态目录不能被设置页放开）
        IgnoreRules rules = IgnoreRules.defaults()
                .ignore(Collections.singletonList(".soloncode"))
                .unignore(Collections.singletonList(".soloncode"))
                .alwaysIgnored(Collections.singletonList(".soloncode"));

        assertTrue(rules.isIgnored(".soloncode", true), "强制排除优先于放行");
        assertTrue(rules.getAlwaysIgnored().contains(".soloncode"));
        // 之后再放行也无效
        assertTrue(rules.unignore(Collections.singletonList(".soloncode")).isIgnored(".soloncode", true));
    }

    @Test
    void alwaysIgnoredAccumulatesAcrossCalls() {
        // 应用层与消费方可能先后叠加：后一次不能覆盖前一次，否则前面的「固定」就能被放行掉
        IgnoreRules rules = IgnoreRules.defaults()
                .alwaysIgnored(Collections.singletonList(".git"))
                .alwaysIgnored(Collections.singletonList(".hg"))
                .unignore(Arrays.asList(".git", ".hg"));

        assertEquals(new HashSet<>(Arrays.asList(".git", ".hg")), rules.getAlwaysIgnored());
        assertTrue(rules.isIgnored(".git", true), "先加的固定项仍然放行不掉");
        assertTrue(rules.isIgnored(".hg", true));

        // 固定忽略也优先于之后的固定可见
        assertTrue(rules.alwaysVisible(Collections.singletonList(".git")).isIgnored(".git", true));
    }

    @Test
    void alwaysVisibleOutranksIgnoreListInAnyOrder() {
        // 功能目录（附件）藏掉会让功能直接失效，优先级高于排除表；与调用顺序无关
        IgnoreRules before = IgnoreRules.defaults()
                .ignore(Collections.singletonList(".files"))
                .alwaysVisible(Collections.singletonList(".files"));
        IgnoreRules after = IgnoreRules.defaults()
                .alwaysVisible(Collections.singletonList(".files"))
                .ignore(Collections.singletonList(".files"));

        for (IgnoreRules rules : Arrays.asList(before, after)) {
            assertFalse(rules.isIgnored(".files", true), "强制可见优先于排除表");
            assertTrue(rules.isIgnored(".files", false), "固定可见只对目录生效");
        }
    }

    @Test
    void hideDotNamesIsSwitchable() {
        // 终端 ls 有独立的 show_hidden 参数，不能提前把点号名排掉，否则参数永远失效
        IgnoreRules rules = IgnoreRules.defaults().hideDotNames(false);

        assertFalse(rules.isIgnored(".env", true), "关闭后点号名不再自动隐藏");
        assertTrue(rules.isIgnored(".git", true), "排除表命中仍然生效");
    }

    @Test
    void noneIgnoresNothingUntilNamesAreAdded() {
        IgnoreRules none = IgnoreRules.none();

        assertFalse(none.isIgnored("target", true), "不含默认表");
        assertFalse(none.isIgnored(".env", true), "不按点号隐藏");
        assertFalse(none.isRespectGitignore(), "不遵守 .gitignore");
        assertFalse(none.isIgnored("", true), "空名字不忽略");
        assertFalse(none.isIgnored(null, true), "null 名字不忽略");

        IgnoreRules some = none.ignore(Arrays.asList(".git", "build"));
        assertTrue(some.isIgnored(".git", true));
        assertTrue(some.isIgnored("build", true));
        assertFalse(some.isIgnored("target", true));
    }

    @Test
    void normalizeDropsBlankPathLikeAndDuplicateEntries() {
        List<String> input = Arrays.asList(
                " dist ", "", "   ", null, "..", ".", "a/b", "a\\b", "dist", "coverage",
                "*.log", "tmp?", "[ab]", "{a,b}", "!keep");

        assertEquals(new HashSet<>(Arrays.asList("dist", "coverage")),
                IgnoreRules.normalize(input), "去空白、丢空串、路径片段与通配符、去重");
        assertTrue(IgnoreRules.isValidName(".idea"));
        assertFalse(IgnoreRules.isValidName("*.log"));
        assertFalse(IgnoreRules.isValidName(null));
        assertTrue(IgnoreRules.normalize(null).isEmpty());
        assertTrue(IgnoreRules.normalize(Collections.<String>emptyList()).isEmpty());
    }

    @Test
    void isIgnoredPathMatchesAnySegment() {
        IgnoreRules rules = IgnoreRules.defaults();

        assertTrue(rules.isIgnoredPath(Paths.get("src/.git/objects/ab")));
        assertTrue(rules.ignore(Collections.singletonList("node_modules"))
                .isIgnoredPath(Paths.get("src/node_modules/lib/index.js")));
        assertFalse(rules.isIgnoredPath(Paths.get("src/main/App.java")));
        assertFalse(rules.isIgnoredPath(null));
    }

    @Test
    void instancesAreImmutable() {
        // 引擎持有后整体热替换：调整方法必须返回新实例，不能改到共享引用
        IgnoreRules base = IgnoreRules.defaults();
        IgnoreRules changed = base.ignore(Collections.singletonList("out"));

        assertFalse(base.isIgnored("out", true), "原实例不受影响");
        assertTrue(changed.isIgnored("out", true));
        assertTrue(IgnoreRules.defaults() == base, "默认实例可复用（无状态）");
    }
}
