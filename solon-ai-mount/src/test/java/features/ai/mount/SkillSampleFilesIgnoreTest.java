package features.ai.mount;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.mount.Mount;
import org.noear.solon.ai.mount.MountManager;
import org.noear.solon.ai.mount.MountType;
import org.noear.solon.ai.mount.catalog.DefaultSkillCatalog;
import org.noear.solon.ai.mount.catalog.SkillContent;
import org.noear.solon.ai.mount.source.FileMountSource;
import org.noear.solon.ai.ignore.IgnoreRules;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 技能文件清单按「相对路径逐段」判定排除。
 *
 * <p>历史缺陷：只拿文件名比对排除表，{@code node_modules/x/index.js}、{@code .git/config}
 * 这类「目录应忽略」的条目照样进清单，白白占掉 500 条名额。</p>
 */
public class SkillSampleFilesIgnoreTest {
    @TempDir
    Path tempDir;

    @Test
    public void sampleFilesSkipsIgnoredDirectoriesBySegment() throws Exception {
        Path skill = Files.createDirectories(tempDir.resolve("skills/demo"));
        write(skill.resolve("SKILL.md"), "---\nname: demo\ndescription: demo skill\n---\nbody");
        write(skill.resolve("scripts/run.mjs"), "x");
        write(skill.resolve("node_modules/pkg/index.js"), "x");
        write(skill.resolve(".git/config"), "x");
        write(skill.resolve("out/report.txt"), "x");

        MountManager manager = new MountManager(tempDir.toString());
        DefaultSkillCatalog catalog = new DefaultSkillCatalog(manager);
        manager.register(Mount.builder().alias("skills").type(MountType.SKILLS)
                .source(FileMountSource.of(tempDir.resolve("skills"))).build());

        String xml = render(catalog);
        assertTrue(xml.contains("scripts/run.mjs"), xml);
        assertTrue(xml.contains("out/report.txt"), "不在排除表的目录照常列出");
        assertFalse(xml.contains("node_modules"), "排除目录下的文件不得列出");
        assertFalse(xml.contains(".git/config"), "点号目录下的文件不得列出");

        // 统一规则下发后按新规则判定
        catalog.ignoreRules(IgnoreRules.defaults().ignore(Collections.singletonList("out")));
        assertFalse(render(catalog).contains("out/report.txt"));
    }

    @Test
    public void sampleFilesKeepDistAndBuildBecauseTheyMayBeSkillOutputs() throws Exception {
        // dist / build 可能就是技能自己的产物或脚本目录，藏掉会让模型以为文件不存在
        Path skill = Files.createDirectories(tempDir.resolve("skills/tool"));
        write(skill.resolve("SKILL.md"), "---\nname: tool\ndescription: tool skill\n---\nbody");
        write(skill.resolve("dist/index.js"), "x");
        write(skill.resolve("build/run.sh"), "x");

        MountManager manager = new MountManager(tempDir.toString());
        DefaultSkillCatalog catalog = new DefaultSkillCatalog(manager);
        manager.register(Mount.builder().alias("skills").type(MountType.SKILLS)
                .source(FileMountSource.of(tempDir.resolve("skills"))).build());

        String xml = render(catalog, "@skills/tool");
        assertTrue(xml.contains("dist/index.js"), xml);
        assertTrue(xml.contains("build/run.sh"), xml);
    }

    @Test
    public void ignoredDirectoriesArePrunedBeforeTheEntryQuota() throws Exception {
        // 清单有 500 条名额：事后再筛的话，node_modules 会先把名额占满，真正的脚本反而列不出来
        Path skill = Files.createDirectories(tempDir.resolve("skills/heavy"));
        write(skill.resolve("SKILL.md"), "---\nname: heavy\ndescription: heavy skill\n---\nbody");
        for (int i = 0; i < 600; i++) {
            write(skill.resolve("node_modules/p" + i + "/a.js"), "x");
        }
        write(skill.resolve("zz/run.mjs"), "x");

        MountManager manager = new MountManager(tempDir.toString());
        DefaultSkillCatalog catalog = new DefaultSkillCatalog(manager);
        manager.register(Mount.builder().alias("skills").type(MountType.SKILLS)
                .source(FileMountSource.of(tempDir.resolve("skills"))).build());

        SkillContent content = catalog.readContent("@skills/heavy");
        assertNotNull(content);
        String xml = content.getRenderedText();
        assertTrue(xml.contains("zz/run.mjs"), xml);
        assertFalse(xml.contains("node_modules"));
    }

    private static String render(DefaultSkillCatalog catalog) {
        return render(catalog, "@skills/demo");
    }

    private static String render(DefaultSkillCatalog catalog, String skillId) {
        SkillContent content = catalog.readContent(skillId);
        assertNotNull(content);
        return content.getRenderedText();
    }

    private static void write(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }
}
