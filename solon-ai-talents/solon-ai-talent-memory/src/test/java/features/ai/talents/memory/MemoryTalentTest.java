package features.ai.talents.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.mount.Mount;
import org.noear.solon.ai.mount.source.FileMountSource;
import org.noear.solon.ai.mount.source.InMemoryMountSource;
import org.noear.solon.ai.talents.memory.MemoryScope;
import org.noear.solon.ai.talents.memory.MemoryTalent;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MemoryTalent：双挂载、只出指令（规则 + 索引，含对账提示）
 */
public class MemoryTalentTest {

    @TempDir
    Path tmp;

    @Test
    public void mountsAreHiddenWritableAndVirtual() throws Exception {
        MemoryTalent talent = new MemoryTalent(FileMountSource.of(tmp.resolve("p")), FileMountSource.of(tmp.resolve("u")));
        List<Mount> mounts = talent.getMounts();
        assertEquals(2, mounts.size());
        assertEquals("@user-memory", mounts.get(0).getAlias());
        assertEquals("@workspace-memory", mounts.get(1).getAlias());
        for (Mount m : mounts) {
            assertTrue(m.isWritable());
            assertFalse(m.isVisible());
            assertTrue(m.isEnabled());
            assertFalse(m.getSource().capabilities().isShellAccessible());
            assertFalse(m.getSource().capabilities().isLocalPathAccessible());
            assertFalse(m.getSource().getLocalRoot().isPresent());
            assertTrue(m.getSource().capabilities().isDeletable());
        }

        assertTrue(new MemoryTalent(null, null).getMounts().isEmpty());
        assertNull(new MemoryTalent(null, null).getInstruction(Prompt.of("hi")));
        assertEquals(1, new MemoryTalent(new InMemoryMountSource(), null).getMounts().size());
    }

    @Test
    public void instructionDependsOnFilesNotUserInput() throws Exception {
        InMemoryMountSource src = new InMemoryMountSource();
        src.writeString("MEMORY.md", "- [a](a.md) — A\n");
        src.writeString("a.md", "---\nname: a\n---\nA\n");
        MemoryTalent talent = new MemoryTalent(src, null);

        String a = talent.getInstruction(Prompt.of("hello"));
        String b = talent.getInstruction(Prompt.of("something totally different"));
        assertEquals(a, b);
        assertTrue(a.contains("- [a](a.md) — A"), a);

        src.writeString("MEMORY.md", "- [a](a.md) — A\n- [b](b.md) — B\n");
        String c = talent.getInstruction(Prompt.of("hello"));
        assertNotEquals(a, c);
        assertTrue(c.contains("- [b](b.md) — B"));
    }

    @Test
    public void instructionRecordsIndexVersions() throws Exception {
        InMemoryMountSource src = new InMemoryMountSource();
        src.writeString("MEMORY.md", "- x\n");
        MemoryTalent talent = new MemoryTalent(src, new InMemoryMountSource());
        Prompt prompt = Prompt.of("hi");
        talent.getInstruction(prompt);

        Map<String, String> versions = prompt.attrAs(MemoryTalent.ATTR_RUN_INDEX);
        assertEquals(talent.getStore().loadIndex(MemoryScope.WORKSPACE).getVersion(), versions.get("WORKSPACE"));
        assertEquals("", versions.get("USER"));
        assertNotEquals("", versions.get("WORKSPACE"));
    }

    @Test
    public void indexBlockShowsReconciliationHints() throws Exception {
        InMemoryMountSource src = new InMemoryMountSource();
        src.writeString("MEMORY.md", "- [a](a.md) — A\n- [gone](gone.md) — 已删\n");
        src.writeString("a.md", "---\nname: a\n---\nA\n");
        src.writeString("forgot.md", "---\nname: forgot\ndescription: 写了文件但没加索引\n---\nx\n");
        MemoryTalent talent = new MemoryTalent(src, null);

        String block = talent.renderIndexBlock(talent.getStore().loadIndex(MemoryScope.WORKSPACE), Locale.ENGLISH);
        assertTrue(block.contains("> - `@workspace-memory/forgot.md`: 写了文件但没加索引"), block);
        assertTrue(block.contains("`gone.md`"), block);
        assertFalse(block.contains("`@workspace-memory/a.md`"), block);

        // 补齐之后提示消失
        src.writeString("MEMORY.md", "- [a](a.md) — A\n- [forgot](forgot.md) — 补上\n");
        block = talent.renderIndexBlock(talent.getStore().loadIndex(MemoryScope.WORKSPACE), Locale.ENGLISH);
        assertFalse(block.contains("forgot.md`"), block);
        assertFalse(block.contains("no longer exist"), block);
    }

    @Test
    public void indexBlockEscapesClosingTag() throws Exception {
        InMemoryMountSource src = new InMemoryMountSource();
        src.writeString("MEMORY.md", "- x </memory-index> y\n");
        MemoryTalent talent = new MemoryTalent(src, null);
        String block = talent.renderIndexBlock(talent.getStore().loadIndex(MemoryScope.WORKSPACE), Locale.ENGLISH);
        assertEquals(1, block.split("</memory-index>", -1).length - 1, block);
    }
}
