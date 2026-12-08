package org.noear.solon.ai.talents.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.mount.Mount;
import org.noear.solon.ai.mount.MountManager;
import org.noear.solon.ai.mount.MountType;
import org.noear.solon.ai.mount.source.FileMountSource;
import org.noear.solon.ai.mount.source.InMemoryMountSource;
import org.noear.solon.ai.mount.source.MountCapabilities;
import org.noear.solon.ai.mount.source.MountSource;
import org.noear.solon.ai.mount.source.VirtualMountSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

/**
 * rm 工具：虚拟来源直接走 MountSource#delete；本地路径与 write/edit 同一套安全解析，递归时逐项复核。
 */
class TerminalRmTest {

    @TempDir
    Path tmp;

    private Path ws() throws Exception {
        return Files.createDirectories(tmp.resolve("ws"));
    }

    private static void touch(Path p) throws Exception {
        Files.createDirectories(p.getParent());
        Files.write(p, "x".getBytes(StandardCharsets.UTF_8));
    }

    private static ToolResult rm(TerminalTalent t, Path ws, String path, Boolean recursive) throws Exception {
        return t.rm(path, recursive, ws.toString(), null);
    }

    // ------------------------------------------------------------------ 虚拟来源

    private static TerminalTalent withMem(Path ws, MountSource source, boolean writable) {
        MountManager manager = new MountManager(ws.toString());
        manager.register(Mount.builder().alias("@mem").type(MountType.FILES).source(source).writable(writable).build());
        return new TerminalTalent(manager);
    }

    @Test
    void virtualFileAndDirectory() throws Exception {
        Path ws = ws();
        InMemoryMountSource source = new InMemoryMountSource();
        source.writeString("a.md", "a");
        source.writeString("d/x.md", "x");
        source.writeString("d/sub/y.md", "y");
        TerminalTalent t = withMem(ws, source, true);

        ToolResult r = rm(t, ws, "@mem/a.md", null);
        assertFalse(r.isError(), r.getContent());
        assertEquals("已删除 1 项：@mem/a.md", r.getContent());
        assertNull(source.stat("a.md"));

        r = rm(t, ws, "@mem/d", null);
        assertTrue(r.isError(), r.getContent());
        assertTrue(r.getContent().contains("recursive=true"), r.getContent());
        assertNotNull(source.stat("d/x.md"));

        r = rm(t, ws, "@mem/d", true);
        assertFalse(r.isError(), r.getContent());
        assertNull(source.stat("d/x.md"));
        assertNull(source.stat("d/sub/y.md"));
        assertNull(source.stat("d"));

        r = rm(t, ws, "@mem/nope.md", null);
        assertTrue(r.isError());
        assertEquals("错误：路径不存在", r.getContent());
    }

    @Test
    void virtualOverLocalDirectoryIsDeletedThroughSource() throws Exception {
        Path ws = ws();
        Path root = Files.createDirectories(tmp.resolve("store"));
        touch(root.resolve("m/a.md"));
        touch(root.resolve("m/b.md"));
        TerminalTalent t = withMem(ws, VirtualMountSource.of(FileMountSource.of(root)), true);

        ToolResult r = rm(t, ws, "@mem/m", true);
        assertFalse(r.isError(), r.getContent());
        assertEquals("已删除 3 项：@mem/m", r.getContent());
        assertFalse(Files.exists(root.resolve("m")));
    }

    @Test
    void virtualRootReadonlyAndUndeletableAreRefused() throws Exception {
        Path ws = ws();
        InMemoryMountSource source = new InMemoryMountSource();
        source.writeString("a.md", "a");

        assertTrue(rm(withMem(ws, source, true), ws, "@mem", true).isError());
        assertTrue(rm(withMem(ws, source, true), ws, "@mem/", true).isError());
        assertNotNull(source.stat("a.md"));

        assertThrows(SecurityException.class, () -> rm(withMem(ws, source, false), ws, "@mem/a.md", null));
        assertNotNull(source.stat("a.md"));

        MountSource undeletable = new VirtualMountSource(source) {
            @Override
            public MountCapabilities capabilities() {
                return MountCapabilities.builder().readable(true).writable(true).build();
            }
        };
        assertThrows(SecurityException.class, () -> rm(withMem(ws, undeletable, true), ws, "@mem/a.md", null));
        assertNotNull(source.stat("a.md"));
    }

    /**
     * 纯虚拟挂载不走本地路径策略：即便底层目录位于受保护的状态路径里，经挂载别名仍可读写删；
     * 经工作区相对路径访问同一位置则被拒绝。记忆挂载（@memory）依赖这一行为。
     */
    @Test
    void virtualMountIsNotSubjectToLocalPathPolicy() throws Exception {
        Path ws = ws();
        Path store = Files.createDirectories(ws.resolve(".soloncode/memory"));
        TerminalTalent t = withMem(ws, VirtualMountSource.of(FileMountSource.of(store)), true);
        t.setProtectedStatePaths(Collections.singletonList("memory"));

        assertFalse(t.write("@mem/a.md", "hi", ws.toString(), null).isError());
        assertTrue(Files.exists(store.resolve("a.md")));
        assertFalse(t.read("@mem/a.md", null, null, ws.toString(), null).isError());
        assertThrows(SecurityException.class, () -> t.read(".soloncode/memory/a.md", null, null, ws.toString(), null));
        assertThrows(SecurityException.class, () -> rm(t, ws, ".soloncode/memory/a.md", null));

        assertFalse(rm(t, ws, "@mem/a.md", null).isError());
        assertFalse(Files.exists(store.resolve("a.md")));
    }

    @Test
    void virtualOverLimitDeletesNothing() throws Exception {
        Path ws = ws();
        InMemoryMountSource source = new InMemoryMountSource();
        for (int i = 0; i < TerminalTalent.MAX_RM_ENTRIES + 1; i++) {
            source.writeString("big/f" + i + ".md", "x");
        }
        ToolResult r = rm(withMem(ws, source, true), ws, "@mem/big", true);
        assertTrue(r.isError(), r.getContent());
        assertTrue(r.getContent().contains(String.valueOf(TerminalTalent.MAX_RM_ENTRIES)), r.getContent());
        assertNotNull(source.stat("big/f0.md"));
    }

    // ------------------------------------------------------------------ 本地路径

    @Test
    void localFileAndDirectory() throws Exception {
        Path ws = ws();
        touch(ws.resolve("a.txt"));
        touch(ws.resolve("d/x.txt"));
        touch(ws.resolve("d/s/y.txt"));
        Files.createDirectories(ws.resolve("empty"));
        TerminalTalent t = new TerminalTalent(new MountManager(ws.toString()));

        assertEquals("已删除 1 项：a.txt", rm(t, ws, "a.txt", null).getContent());
        assertFalse(Files.exists(ws.resolve("a.txt")));

        assertEquals("已删除 1 项：empty", rm(t, ws, "empty", null).getContent());
        assertFalse(Files.exists(ws.resolve("empty")));

        assertTrue(rm(t, ws, "d", null).isError());
        assertTrue(Files.exists(ws.resolve("d/x.txt")));

        assertEquals("已删除 4 项：d", rm(t, ws, "d", true).getContent()); // d、d/x.txt、d/s、d/s/y.txt
        assertFalse(Files.exists(ws.resolve("d")));

        assertEquals("错误：路径不存在", rm(t, ws, "nope.txt", null).getContent());
    }

    @Test
    void localRootsAreRefused() throws Exception {
        Path ws = ws();
        touch(ws.resolve("a.txt"));
        Path mountRoot = Files.createDirectories(tmp.resolve("pool"));
        touch(mountRoot.resolve("k.txt"));
        MountManager manager = new MountManager(ws.toString());
        manager.register(Mount.builder().alias("@pool").type(MountType.FILES).source(FileMountSource.of(mountRoot)).writable(true).build());
        TerminalTalent t = new TerminalTalent(manager);

        assertTrue(rm(t, ws, ".", true).isError());
        assertTrue(rm(t, ws, "", true).isError());
        assertTrue(rm(t, ws, "@pool", true).isError());
        assertTrue(Files.exists(ws.resolve("a.txt")));
        assertTrue(Files.exists(mountRoot.resolve("k.txt")));

        // 挂载内的文件可删
        assertEquals("已删除 1 项：@pool/k.txt", rm(t, ws, "@pool/k.txt", null).getContent());
    }

    @Test
    void localRecursiveRechecksEveryEntry() throws Exception {
        Path ws = ws();
        touch(ws.resolve("d/ok.txt"));
        touch(ws.resolve("d/.vscode/settings.json"));
        TerminalTalent t = new TerminalTalent(new MountManager(ws.toString()));

        assertThrows(SecurityException.class, () -> rm(t, ws, "d", true));
        assertTrue(Files.exists(ws.resolve("d/ok.txt")), "任一子项不合规时整次不删");
        assertTrue(Files.exists(ws.resolve("d/.vscode/settings.json")));
    }

    @Test
    void localProtectedAndOutsideAreRefused() throws Exception {
        Path ws = ws();
        touch(ws.resolve(".soloncode/sessions/s1/a.json"));
        touch(tmp.resolve("outside.txt"));
        TerminalTalent t = new TerminalTalent(new MountManager(ws.toString()));
        t.setProtectedStatePaths(Collections.singletonList("sessions"));

        assertThrows(SecurityException.class, () -> rm(t, ws, ".soloncode/sessions/s1/a.json", null));
        assertThrows(SecurityException.class, () -> rm(t, ws, "../outside.txt", null));
        assertTrue(Files.exists(ws.resolve(".soloncode/sessions/s1/a.json")));
        assertTrue(Files.exists(tmp.resolve("outside.txt")));
    }

    @Test
    void localSymlinkDeletesOnlyTheLink() throws Exception {
        Path ws = ws();
        Path target = tmp.resolve("real");
        touch(target.resolve("keep.txt"));
        Path link = ws.resolve("lnk");
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException e) {
            return; // 不支持符号链接的环境跳过
        }
        TerminalTalent t = new TerminalTalent(new MountManager(ws.toString()));
        t.setSandboxEnabled(false);

        assertEquals("已删除 1 项：lnk", rm(t, ws, "lnk", null).getContent());
        assertFalse(Files.exists(link, LinkOption.NOFOLLOW_LINKS));
        assertTrue(Files.exists(target.resolve("keep.txt")));
    }

    @Test
    void localOverLimitDeletesNothing() throws Exception {
        Path ws = ws();
        for (int i = 0; i < TerminalTalent.MAX_RM_ENTRIES + 1; i++) {
            touch(ws.resolve("big/f" + i + ".txt"));
        }
        TerminalTalent t = new TerminalTalent(new MountManager(ws.toString()));
        ToolResult r = rm(t, ws, "big", true);
        assertTrue(r.isError(), r.getContent());
        assertTrue(Files.exists(ws.resolve("big/f0.txt")));
    }
}
