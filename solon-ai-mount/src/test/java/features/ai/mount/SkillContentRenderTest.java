package features.ai.mount;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.mount.Mount;
import org.noear.solon.ai.mount.MountManager;
import org.noear.solon.ai.mount.MountType;
import org.noear.solon.ai.mount.catalog.DefaultSkillCatalog;
import org.noear.solon.ai.mount.catalog.SkillContent;
import org.noear.solon.ai.mount.source.FileMountSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 技能加载结果对齐 opencode 的 {@code <skill_content>}：去掉 frontmatter、写明根目录、文件清单取样 10 条；
 * frontmatter 的 {@code disable-model-invocation} 进入技能描述。
 */
public class SkillContentRenderTest {
    @TempDir
    Path tempDir;

    private DefaultSkillCatalog catalog() {
        MountManager manager = new MountManager(tempDir.toString());
        DefaultSkillCatalog catalog = new DefaultSkillCatalog(manager);
        manager.register(Mount.builder().alias("skills").type(MountType.SKILLS)
                .source(FileMountSource.of(tempDir.resolve("skills"))).build());
        return catalog;
    }

    @Test
    public void renderedLikeOpencode() throws Exception {
        Path skill = Files.createDirectories(tempDir.resolve("skills/demo"));
        write(skill.resolve("SKILL.md"), "---\nname: demo\ndescription: demo skill\n---\n\n# Demo\n\nbody line\n");
        for (int i = 0; i < 15; i++) {
            write(skill.resolve(String.format("references/r%02d.md", i)), "x");
        }

        SkillContent content = catalog().readContent("@skills/demo");
        assertNotNull(content);
        String xml = content.getRenderedText();

        assertTrue(xml.startsWith("<skill_content name=\"demo\">\n# Skill: demo\n\n# Demo\n\nbody line\n"), xml);
        assertFalse(xml.contains("description: demo skill"), "正文不带 frontmatter");
        assertTrue(xml.contains("Base directory for this skill: @skills/demo\n"), xml);
        assertTrue(xml.contains("Note: file list is sampled."));
        assertTrue(xml.contains("<file>@skills/demo/references/r00.md</file>"), xml);
        assertTrue(xml.contains("<file>@skills/demo/references/r09.md</file>"), xml);
        assertFalse(xml.contains("r10.md"), "只取样 10 条");
        assertFalse(xml.contains("SKILL.md</file>"), "不列标记文件");
        assertFalse(xml.contains("re-read"), "不再引导反复读取");
        assertTrue(xml.endsWith("</skill_files>\n</skill_content>"), xml);
        // 原文保持不变（宿主可能需要）
        assertTrue(content.getText().startsWith("---\nname: demo"));
    }

    @Test
    public void fileListOnlySaysSampledWhenTruncated() throws Exception {
        write(tempDir.resolve("skills/few/SKILL.md"), "---\ndescription: x\n---\nbody");
        write(tempDir.resolve("skills/few/scripts/run.sh"), "x");
        write(tempDir.resolve("skills/none/SKILL.md"), "---\ndescription: x\n---\nbody");

        DefaultSkillCatalog catalog = catalog();
        String few = catalog.readContent("@skills/few").getRenderedText();
        assertTrue(few.contains("<file>@skills/few/scripts/run.sh</file>"), few);
        assertFalse(few.contains("sampled"), "没截断就不说取样：" + few);

        String none = catalog.readContent("@skills/none").getRenderedText();
        assertFalse(none.contains("<skill_files>"), "没有附带文件就不出空块：" + none);
        assertTrue(none.endsWith("relative to this base directory.\n</skill_content>"), none);
    }

    @Test
    public void skillNameIsEscapedInAttribute() throws Exception {
        write(tempDir.resolve("skills/a&b/SKILL.md"), "---\ndescription: x\n---\nbody");

        SkillContent content = catalog().readContent("@skills/a&b");
        assertNotNull(content);
        assertTrue(content.getRenderedText().startsWith("<skill_content name=\"a&amp;b\">\n# Skill: a&b\n"),
                content.getRenderedText());
    }

    @Test
    public void disableModelInvocationIsParsed() throws Exception {
        write(tempDir.resolve("skills/manual/SKILL.md"),
                "---\nname: manual\ndescription: manual only\ndisable-model-invocation: true\n---\nbody");
        write(tempDir.resolve("skills/auto/SKILL.md"), "---\nname: auto\ndescription: auto\n---\nbody");

        DefaultSkillCatalog catalog = catalog();
        assertFalse(catalog.getDescriptor("@skills/manual").isModelInvocable());
        assertTrue(catalog.getDescriptor("@skills/auto").isModelInvocable());
    }

    @Test
    public void noFrontmatterKeepsBody() throws Exception {
        write(tempDir.resolve("skills/plain/SKILL.md"), "# Plain\n\n---\n\ntext");

        SkillContent content = catalog().readContent("@skills/plain");
        assertNotNull(content);
        assertTrue(content.getRenderedText().contains("# Skill: plain\n\n# Plain\n\n---\n\ntext\n"), content.getRenderedText());
        assertEquals(0, content.getRenderedText().indexOf("<skill_content"));
    }

    private static void write(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }
}
