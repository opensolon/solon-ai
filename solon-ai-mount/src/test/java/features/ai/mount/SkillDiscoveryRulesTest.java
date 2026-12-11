package features.ai.mount;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.mount.Mount;
import org.noear.solon.ai.mount.MountManager;
import org.noear.solon.ai.mount.MountType;
import org.noear.solon.ai.mount.catalog.DefaultSkillCatalog;
import org.noear.solon.ai.mount.source.FileMountSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 技能发现规则（与 opencode、deepseek-harness 对齐的细节）：
 * frontmatter 布尔值的写法、技能目录里嵌套的 SKILL.md。
 */
public class SkillDiscoveryRulesTest {
    @TempDir
    Path tempDir;

    private DefaultSkillCatalog catalog(String alias, Path root) {
        MountManager manager = new MountManager(tempDir.toString());
        DefaultSkillCatalog catalog = new DefaultSkillCatalog(manager);
        manager.register(Mount.builder().alias(alias).type(MountType.SKILLS)
                .source(FileMountSource.of(root)).build());
        return catalog;
    }

    @Test
    public void disableModelInvocationAcceptsCommonBooleanSpellings() throws Exception {
        Path root = tempDir.resolve("skills");
        String[] on = {"true", "yes", "on", "1", "'yes'", "\"1\"", "TRUE", "Yes"};
        String[] off = {"false", "no", "off", "0", "'no'", "maybe"};
        for (int i = 0; i < on.length; i++) {
            write(root.resolve("on" + i + "/SKILL.md"), "---\ndescription: x\ndisable-model-invocation: " + on[i] + "\n---\nbody");
        }
        for (int i = 0; i < off.length; i++) {
            write(root.resolve("off" + i + "/SKILL.md"), "---\ndescription: x\ndisable-model-invocation: " + off[i] + "\n---\nbody");
        }
        write(root.resolve("unset/SKILL.md"), "---\ndescription: x\n---\nbody");

        DefaultSkillCatalog catalog = catalog("@skills", root);
        for (int i = 0; i < on.length; i++) {
            assertFalse(catalog.getDescriptor("@skills/on" + i).isModelInvocable(), "应识别为真：" + on[i]);
        }
        for (int i = 0; i < off.length; i++) {
            assertTrue(catalog.getDescriptor("@skills/off" + i).isModelInvocable(), "应识别为假或未设置：" + off[i]);
        }
        assertTrue(catalog.getDescriptor("@skills/unset").isModelInvocable());
    }

    @Test
    public void markerInsideAnotherSkillIsNotASeparateSkill() throws Exception {
        Path root = tempDir.resolve("skills");
        write(root.resolve("pdf/SKILL.md"), "---\ndescription: pdf\n---\nbody");
        write(root.resolve("pdf/examples/SKILL.md"), "---\ndescription: example\n---\nbody");
        write(root.resolve("group/docx/SKILL.md"), "---\ndescription: docx\n---\nbody");

        DefaultSkillCatalog catalog = catalog("@skills", root);
        assertNotNull(catalog.getDescriptor("@skills/pdf"));
        assertNull(catalog.getDescriptor("@skills/pdf/examples"), "技能目录里的 SKILL.md 是资料，不是另一个技能");
        assertNotNull(catalog.getDescriptor("@skills/group/docx"), "上层不是技能目录时照常发现");
        assertEquals(2, catalog.getDescriptors().size());
        // 用文件工具照常能读到（技能根目录下的资料）
        assertNotNull(catalog.readContent("@skills/pdf"));
    }

    private static void write(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }
}
