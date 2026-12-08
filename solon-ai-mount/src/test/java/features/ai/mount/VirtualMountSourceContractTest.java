package features.ai.mount;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.mount.source.FileMountSource;
import org.noear.solon.ai.mount.source.InMemoryMountSource;
import org.noear.solon.ai.mount.source.MountCapabilities;
import org.noear.solon.ai.mount.source.MountSource;
import org.noear.solon.ai.mount.source.VirtualMountSource;
import org.noear.solon.ai.mount.testkit.MountSourceContract;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** {@link VirtualMountSource} 包装本地与内存来源都跑通 {@link MountSourceContract}，且隐藏本地通道。 */
public class VirtualMountSourceContractTest {

    @Nested
    public class OverFile extends MountSourceContract {
        @TempDir
        Path tempDir;

        @Override
        protected MountSource create() {
            return VirtualMountSource.of(FileMountSource.of(tempDir));
        }

        @Test
        public void hidesLocalChannels() throws Exception {
            MountCapabilities c = source.capabilities();
            assertFalse(c.isLocalPathAccessible());
            assertFalse(c.isShellAccessible());
            assertFalse(c.isMaterializable());
            assertTrue(c.isWritable());
            assertTrue(c.isDeletable());
            assertTrue(c.isVersioned());
            assertTrue(c.isAtomicWrite());

            assertFalse(source.getLocalRoot().isPresent());
            assertFalse(source.getLocalPath("a.md").isPresent());
            assertFalse(source.materialize("a.md", tempDir).isPresent());

            source.writeString("a.md", "hi");
            assertEquals("hi", new String(Files.readAllBytes(tempDir.resolve("a.md")), "UTF-8"));
        }
    }

    @Nested
    public class OverInMemory extends MountSourceContract {
        @Override
        protected MountSource create() {
            return VirtualMountSource.of(new InMemoryMountSource());
        }
    }

    @Test
    public void ofIsIdempotentAndNullSafe() {
        MountSource v = VirtualMountSource.of(new InMemoryMountSource());
        assertSame(v, VirtualMountSource.of(v));
        assertNull(VirtualMountSource.of(null));
    }
}
