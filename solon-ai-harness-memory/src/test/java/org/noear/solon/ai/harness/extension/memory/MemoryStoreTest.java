package org.noear.solon.ai.harness.extension.memory;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.mount.source.InMemoryMountSource;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MemoryStore：索引加载（去注释、截断）、索引与文件对账、清单扫描、作用域路径归属
 */
public class MemoryStoreTest {

    @Test
    public void indexStripsFrontmatterAndCommentsAndTruncates() throws Exception {
        InMemoryMountSource src = new InMemoryMountSource();
        src.writeString("MEMORY.md", "---\ntitle: idx\n---\n<!-- hidden -->\n- one\n- two <!-- inline --> tail\n```\n<!-- kept in fence -->\n```\n- three\n");
        MemoryStore store = new MemoryStore(src, null);

        MemoryIndex index = store.loadIndex(MemoryScope.WORKSPACE);
        assertFalse(index.isTruncated());
        assertFalse(index.getContent().contains("title: idx"));
        assertFalse(index.getContent().contains("hidden"));
        assertFalse(index.getContent().contains("inline"));
        assertTrue(index.getContent().contains("- two  tail"), index.getContent());
        assertTrue(index.getContent().contains("<!-- kept in fence -->"));
        assertTrue(index.getContent().startsWith("- one"), index.getContent());

        store.indexLimit(MemoryScope.WORKSPACE, 2, 25_000);
        index = store.loadIndex(MemoryScope.WORKSPACE);
        assertTrue(index.isTruncated());
        assertEquals(2, index.getMaxLines());
        assertEquals("- one\n- two  tail", index.getContent());

        StringBuilder longLine = new StringBuilder();
        for (int i = 0; i < 50; i++) {
            longLine.append("- entry ").append(i).append(" ").append("0123456789").append('\n');
        }
        src.writeString("MEMORY.md", longLine.toString());
        store.indexLimit(MemoryScope.WORKSPACE, 1000, 200);
        index = store.loadIndex(MemoryScope.WORKSPACE);
        assertTrue(index.isTruncated());
        assertTrue(index.getContent().length() <= 200);
        assertTrue(index.getContent().endsWith("0123456789"), "按行截断：" + index.getContent());
    }

    @Test
    public void syncIndexRepairsIncrementallyAndKeepsModelLines() throws Exception {
        InMemoryMountSource ws = new InMemoryMountSource();
        ws.writeString("MEMORY.md", "# 项目记忆\n<!-- 模型维护 -->\n- [JDK 8 限制](jdk8.md) — 模型写的钩子\n- [已删](gone.md) — 指向已删文件\n\n");
        ws.writeString("jdk8.md", "---\nname: jdk8\ndescription: 文件里的描述\n---\nx\n");
        ws.writeString("b-new.md", "---\nname: b [new]\ndescription: 漏写索引\n---\nx\n");
        ws.writeString("a-new.md", "正文第一行\n");
        MemoryStore store = new MemoryStore(ws, null);

        assertTrue(store.syncIndex(MemoryScope.WORKSPACE));
        assertEquals("# 项目记忆\n<!-- 模型维护 -->\n- [JDK 8 限制](jdk8.md) — 模型写的钩子\n"
                        + "- [a-new](a-new.md) — 正文第一行\n- [b  new](b-new.md) — 漏写索引\n",
                ws.readStringOrNull("MEMORY.md"), "模型写的行原样保留；补的行按路径排序追加；指向已删文件的行去掉");
        MemoryIndex index = store.loadIndex(MemoryScope.WORKSPACE);
        assertEquals(0, index.getOrphanTotal());
        assertTrue(index.getMissing().isEmpty());

        assertFalse(store.syncIndex(MemoryScope.WORKSPACE), "已一致：不改");
        assertFalse(store.syncIndex(MemoryScope.USER), "未启用的作用域");

        InMemoryMountSource fresh = new InMemoryMountSource();
        fresh.writeString("x.md", "---\nname: x\n---\n第一行\n");
        MemoryStore noIndex = new MemoryStore(fresh, null);
        assertTrue(noIndex.syncIndex(MemoryScope.WORKSPACE));
        assertEquals("- [x](x.md) — 第一行\n", fresh.readStringOrNull("MEMORY.md"), "没有索引时新建");
    }

    @Test
    public void defaultLimitsPerScope() {
        MemoryStore store = new MemoryStore(new InMemoryMountSource(), new InMemoryMountSource());
        assertEquals(200, store.getIndexMaxLines(MemoryScope.WORKSPACE));
        assertEquals(25_000, store.getIndexMaxChars(MemoryScope.WORKSPACE));
        assertEquals(100, store.getIndexMaxLines(MemoryScope.USER));
        assertEquals(12_000, store.getIndexMaxChars(MemoryScope.USER));
        assertEquals(Arrays.asList(MemoryScope.USER, MemoryScope.WORKSPACE), store.getScopes());
    }

    @Test
    public void missingIndexIsEmpty() throws Exception {
        MemoryStore store = new MemoryStore(new InMemoryMountSource(), null);
        MemoryIndex index = store.loadIndex(MemoryScope.WORKSPACE);
        assertTrue(index.isEmpty());
        assertEquals("", index.getVersion());
        assertTrue(store.loadIndex(MemoryScope.USER).isEmpty());
    }

    @Test
    public void reconcilesIndexWithFiles() throws Exception {
        InMemoryMountSource src = new InMemoryMountSource();
        src.writeString("MEMORY.md", "<!-- [c](commented.md) -->\n"
                + "- [a](a.md) — A\n"
                + "- [b](./sub/b.md#top) — B\n"
                + "- [same](@workspace-memory/c.md) — 带别名\n"
                + "- [gone](gone.md) — 已删\n"
                + "- [web](https://example.com/x.md) — 外链\n"
                + "- [other](@user-memory/u.md) — 别的目录\n");
        src.writeString("a.md", "A");
        src.writeString("sub/b.md", "B");
        src.writeString("c.md", "C");
        src.writeString("orphan.md", "---\nname: orphan\ndescription: 没进索引\n---\nx\n");
        src.writeString("empty.md", "");
        src.writeString(".legacy-20261208/old.md", "old");
        MemoryStore store = new MemoryStore(src, null);

        MemoryIndex index = store.loadIndex(MemoryScope.WORKSPACE);
        assertEquals(1, index.getOrphanTotal());
        assertEquals("orphan.md", index.getOrphans().get(0).getPath());
        assertEquals("没进索引", index.getOrphans().get(0).getDescription());
        assertEquals(Collections.singletonList("gone.md"), index.getMissing());
    }

    @Test
    public void reconciliationWithoutIndexListsAllFiles() throws Exception {
        InMemoryMountSource src = new InMemoryMountSource();
        for (int i = 0; i < 25; i++) {
            src.writeString("m" + i + ".md", "x" + i);
        }
        MemoryStore store = new MemoryStore(src, null);
        MemoryIndex index = store.loadIndex(MemoryScope.WORKSPACE);
        assertTrue(index.isEmpty());
        assertNotEquals("", index.getVersion(), "有文件就有版本");
        assertEquals(25, index.getOrphanTotal());
        assertEquals(20, index.getOrphans().size(), "最多列 20 个");
    }

    @Test
    public void versionChangesWhenFileListChanges() throws Exception {
        InMemoryMountSource src = new InMemoryMountSource();
        src.writeString("MEMORY.md", "- [a](a.md) — A\n");
        src.writeString("a.md", "A");
        MemoryStore store = new MemoryStore(src, null);
        String v1 = store.loadIndex(MemoryScope.WORKSPACE).getVersion();

        src.writeString("a.md", "A changed");
        assertEquals(v1, store.loadIndex(MemoryScope.WORKSPACE).getVersion(), "只改正文不算索引变化");

        src.writeString("b.md", "B");
        assertNotEquals(v1, store.loadIndex(MemoryScope.WORKSPACE).getVersion(), "多了文件（漏写索引）要算变化");
    }

    @Test
    public void manifestReadsFrontmatterWithFallbacks() throws Exception {
        InMemoryMountSource src = new InMemoryMountSource();
        src.writeString("MEMORY.md", "- [a](a.md)\n");
        src.writeString("a.md", "---\nname: alpha\ndescription: 第一条\nmetadata:\n  type: user\n---\n正文 A\n");
        src.writeString("b.md", "# 标题 B\n\n没有 frontmatter 的正文\n");
        src.writeString("c.md", "---\nname: gamma\ndescription: 值里有冒号: 不是合法 YAML\n---\n正文 C 第一行\n");
        src.writeString("legacy-type.md", "---\nname: lt\ndescription: 顶层 type\ntype: reference\n---\nx\n");
        src.writeString("empty.md", "");
        src.writeString(".legacy-20261208/old.md", "---\nname: old\n---\nx\n");
        src.writeString("notes.txt", "not md");
        MemoryStore store = new MemoryStore(src, null);

        List<MemoryManifestEntry> list = store.scanManifest(MemoryScope.WORKSPACE);
        assertEquals(4, list.size(), String.valueOf(list.size()));

        MemoryManifestEntry a = find(list, "a.md");
        assertEquals("alpha", a.getName());
        assertEquals("第一条", a.getDescription());
        assertEquals("user", a.getType());
        assertEquals("@workspace-memory/a.md", a.getLogicalPath());

        MemoryManifestEntry b = find(list, "b.md");
        assertEquals("b", b.getName());
        assertEquals("标题 B", b.getDescription());
        assertNull(b.getType());

        MemoryManifestEntry c = find(list, "c.md");
        assertEquals("c", c.getName(), "不是合法 YAML：元数据整段丢弃，名字退回文件名");
        assertEquals("正文 C 第一行", c.getDescription());

        assertEquals("reference", find(list, "legacy-type.md").getType());
    }

    private static MemoryManifestEntry find(List<MemoryManifestEntry> list, String path) {
        for (MemoryManifestEntry e : list) {
            if (e.getPath().equals(path)) {
                return e;
            }
        }
        fail("missing " + path);
        return null;
    }

    @Test
    public void scopeOwnsPaths() {
        assertEquals(MemoryScope.WORKSPACE, MemoryScope.of("@workspace-memory/a.md"));
        assertEquals(MemoryScope.WORKSPACE, MemoryScope.of("@workspace-memory"));
        assertEquals(MemoryScope.USER, MemoryScope.of("@user-memory/x/y.md"));
        assertNull(MemoryScope.of("@workspace-memory-x/a.md"));
        assertNull(MemoryScope.of("@memory/a.md"), "旧别名已不用");
        assertNull(MemoryScope.of("src/@workspace-memory/a.md"));
        assertNull(MemoryScope.of(null));
    }
}
