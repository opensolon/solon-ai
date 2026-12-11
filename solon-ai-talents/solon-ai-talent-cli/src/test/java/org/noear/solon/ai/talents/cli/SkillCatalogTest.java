package org.noear.solon.ai.talents.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.mount.*;
import org.noear.solon.ai.mount.catalog.DefaultSkillCatalog;
import org.noear.solon.ai.mount.catalog.SkillCatalog;
import org.noear.solon.ai.mount.catalog.SkillContent;
import org.noear.solon.ai.mount.source.FileMountSource;

import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.tool.ToolResult;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class SkillCatalogTest {
    @TempDir Path root;

    @Test
    void duplicateShortNameRequiresUniqueIdAndRespectsDisallow() throws Exception {
        Path first = Files.createDirectories(root.resolve("first/demo"));
        Path second = Files.createDirectories(root.resolve("second/demo"));
        Files.write(first.resolve("SKILL.md"), "---\ndescription: first\n---\n# First\n\nFirst body".getBytes(StandardCharsets.UTF_8));
        Files.write(second.resolve("SKILL.md"), "---\ndescription: second\n---\n# Second\n\nSecond body".getBytes(StandardCharsets.UTF_8));
        MountManager manager = new MountManager(root.toString());
        manager.register(Mount.builder().alias("@first").type(MountType.SKILLS)
                .source(FileMountSource.of(root.resolve("first"))).build());
        manager.register(Mount.builder().alias("@second").type(MountType.SKILLS)
                .source(FileMountSource.of(root.resolve("second"))).build());
        DefaultSkillCatalog catalog = new DefaultSkillCatalog(manager);
        SkillTalent talent = new SkillTalent(catalog);

        assertEquals(2, catalog.getSkillCount());
        assertNull(catalog.getDescriptor("demo"));
        assertNull(catalog.readContent("demo"));
        assertTrue(talent.getInstruction(null).contains("- `@first/demo`:"));
        assertTrue(talent.getInstruction(null).contains("- `@second/demo`:"));
        SkillContent content = catalog.readContent("@first/demo");
        assertNotNull(content);
        assertTrue(content.getText().contains("First body"));
        assertFalse(content.getRenderedText().contains("<skill_files>"), "没有附带文件就不出空块");
        assertTrue(content.getRenderedText().contains("Base directory for this skill: @first/demo"));
        assertEquals("@first/demo", content.getDescriptor().getId());

        catalog.disallowSkill("@first/demo");
        assertEquals(1, catalog.getSkillCount());
        assertNull(catalog.readContent("@first/demo"));
        assertFalse(talent.getInstruction(null).contains("@first/demo"));
        assertTrue(talent.getInstruction(null).contains("- `@second/demo`:"));
        assertTrue(talent.skill("@first/demo", null, null).isError(), "禁用的技能加载不了");
        catalog.allowSkill("@first/demo");
        assertNotNull(catalog.readContent("@first/demo"));
    }

    @Test
    void ambiguousShortNameSelectionIsPreloadedLikeTheList() throws Exception {
        Files.createDirectories(root.resolve("first/demo"));
        Files.createDirectories(root.resolve("second/demo"));
        Files.write(root.resolve("first/demo/SKILL.md"), "---\ndescription: first\n---\n# First\n\nFirst body".getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("second/demo/SKILL.md"), "---\ndescription: second\n---\n# Second\n\nSecond body".getBytes(StandardCharsets.UTF_8));
        MountManager manager = new MountManager(root.toString());
        manager.register(Mount.builder().alias("@first").type(MountType.SKILLS)
                .source(FileMountSource.of(root.resolve("first"))).build());
        manager.register(Mount.builder().alias("@second").type(MountType.SKILLS)
                .source(FileMountSource.of(root.resolve("second"))).build());
        SkillTalent talent = new SkillTalent(new DefaultSkillCatalog(manager)).preloadCharLimit(12000);

        // 智能体声明里写短名 demo：清单列出两个，预加载也要是这两个（原来按名字读取，重名时静默跳过）
        Prompt prompt = Prompt.of("hi");
        SkillTalent.putSelected(prompt, Collections.singletonList("demo"));
        String instruction = talent.getInstruction(prompt);
        assertTrue(instruction.contains("- `@first/demo`:") && instruction.contains("- `@second/demo`:"), instruction);
        assertTrue(instruction.contains("First body") && instruction.contains("Second body"), instruction);
    }

    @Test
    void ampersandInNameIsNotEscapedSoItCanBeCopied() throws Exception {
        Files.createDirectories(root.resolve("pool/r&d"));
        Files.write(root.resolve("pool/r&d/SKILL.md"), "---\ndescription: a & b\n---\n\nRD body".getBytes(StandardCharsets.UTF_8));
        MountManager manager = new MountManager(root.toString());
        manager.register(Mount.builder().alias("@pool").type(MountType.SKILLS)
                .source(FileMountSource.of(root.resolve("pool"))).build());
        SkillTalent talent = new SkillTalent(new DefaultSkillCatalog(manager));

        String instruction = talent.getInstruction(null);
        assertTrue(instruction.contains("- `r&d`: a &amp; b"), "名字不转义 &，描述照常转义：" + instruction);
        assertTrue(talent.skill("r&d", null, null).getContent().contains("RD body"), "照抄清单里的名字能加载");
    }

    @Test
    void duplicateShortNameListsFullIdsAndLoadHintsCandidates() throws Exception {
        Path first = Files.createDirectories(root.resolve("first/demo"));
        Path second = Files.createDirectories(root.resolve("second/demo"));
        Files.write(first.resolve("SKILL.md"), "---\ndescription: first\n---\n# First\n\nFirst body".getBytes(StandardCharsets.UTF_8));
        Files.write(second.resolve("SKILL.md"), "---\ndescription: second\n---\n# Second\n\nSecond body".getBytes(StandardCharsets.UTF_8));
        MountManager manager = new MountManager(root.toString());
        manager.register(Mount.builder().alias("@first").type(MountType.SKILLS)
                .source(FileMountSource.of(root.resolve("first"))).build());
        manager.register(Mount.builder().alias("@second").type(MountType.SKILLS)
                .source(FileMountSource.of(root.resolve("second"))).build());
        DefaultSkillCatalog catalog = new DefaultSkillCatalog(manager);
        SkillTalent talent = new SkillTalent(catalog);

        String instruction = talent.getInstruction(null);
        assertFalse(instruction.contains("- `demo`:"), "重名时不写短名：" + instruction);

        // 用户照短名点名：报错带上可加载的完整标识
        ToolResult ambiguous = talent.skill("demo", null, "en");
        assertTrue(ambiguous.isError());
        assertTrue(ambiguous.getContent().contains("@first/demo, @second/demo"), ambiguous.getContent());

        // 可用名单只留一个：模型看到的只有它，按短名就能加载，报错也不会列出名单外的
        ToolResult scoped = talent.skill("demo", Collections.singletonList("@second/demo"), null);
        assertFalse(scoped.isError(), scoped.getContent());
        assertTrue(scoped.getContent().contains("Second body"));
        ToolResult none = talent.skill("demo", Collections.<String>emptyList(), "en");
        assertFalse(none.getContent().contains("@first/demo"), "不泄露名单外的技能：" + none.getContent());

        // 禁用其中一个：同上
        catalog.disallowSkill("@first/demo");
        ToolResult rest = talent.skill("demo", null, null);
        assertFalse(rest.isError(), rest.getContent());
        assertTrue(rest.getContent().contains("Second body"));
    }

    @Test
    void shortNameResolvingToAnotherSkillIdFallsBackToFullId() throws Exception {
        // @a 下嵌套的技能 b/c（标识 @a/b/c、名称 b/c）；@b 下的技能 c（标识 @b/c）。
        // 目录按名称查找时先试「@ + 名称」当标识，于是 b/c 会解析到 @b/c，不是它自己
        Files.createDirectories(root.resolve("a/b/c"));
        Files.write(root.resolve("a/b/c/SKILL.md"), "---\ndescription: nested\n---\n# Nested\n\nNested body".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(root.resolve("b/c"));
        Files.write(root.resolve("b/c/SKILL.md"), "---\ndescription: other\n---\n# Other\n\nOther body".getBytes(StandardCharsets.UTF_8));
        MountManager manager = new MountManager(root.toString());
        manager.register(Mount.builder().alias("@a").type(MountType.SKILLS)
                .source(FileMountSource.of(root.resolve("a"))).build());
        manager.register(Mount.builder().alias("@b").type(MountType.SKILLS)
                .source(FileMountSource.of(root.resolve("b"))).build());
        SkillTalent talent = new SkillTalent(new DefaultSkillCatalog(manager));

        String instruction = talent.getInstruction(null);
        // 清单里写的名字，照抄后必须加载到同一个技能
        assertFalse(instruction.contains("- `b/c`:"), instruction);
        assertTrue(instruction.contains("- `@a/b/c`:"), instruction);
        assertTrue(talent.skill("@a/b/c", null, null).getContent().contains("Nested body"));
        assertTrue(instruction.contains("- `c`:"), instruction);
        assertTrue(talent.skill("c", null, null).getContent().contains("Other body"));
    }

    @Test
    void disabledMountNotDiscoveredAndRefreshUpdatesIndex() throws Exception {
        Path enabled = Files.createDirectories(root.resolve("enabled/alpha"));
        Path disabled = Files.createDirectories(root.resolve("disabled/beta"));
        Files.write(enabled.resolve("skill.md"), "---\ndescription: alpha\n---\n# Alpha".getBytes(StandardCharsets.UTF_8));
        Files.write(disabled.resolve("SKILL.md"), "---\ndescription: beta\n---\n# Beta".getBytes(StandardCharsets.UTF_8));
        MountManager manager = new MountManager(root.toString());
        manager.register(Mount.builder().alias("@enabled").type(MountType.SKILLS)
                .source(FileMountSource.of(root.resolve("enabled"))).build());
        manager.register(Mount.builder().alias("@disabled").type(MountType.SKILLS).enabled(false)
                .source(FileMountSource.of(root.resolve("disabled"))).build());
        DefaultSkillCatalog catalog = new DefaultSkillCatalog(manager);
        assertEquals(1, catalog.getSkillCount());
        assertNull(catalog.getDescriptor("@disabled/beta"));
        assertEquals("@enabled/alpha", catalog.getDescriptor("alpha").getId());
        assertNotNull(catalog.readContent("alpha"));
        // 短名能唯一定位时清单写短名（省 token），照抄即可加载
        SkillTalent talent = new SkillTalent(catalog);
        assertTrue(talent.getInstruction(null).contains("- `alpha`: "), talent.getInstruction(null));
        assertFalse(talent.getInstruction(null).contains("@enabled/alpha"));
        assertFalse(talent.skill("alpha", null, null).isError());
        Files.createDirectories(root.resolve("enabled/gamma"));
        Files.write(root.resolve("enabled/gamma/SKILL.md"), "---\ndescription: gamma\n---\n# Gamma".getBytes(StandardCharsets.UTF_8));
        catalog.refresh();
        assertEquals(2, catalog.getSkillCount());
        assertEquals("@enabled/gamma", catalog.getDescriptor("gamma").getId());
    }
}
