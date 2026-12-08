package org.noear.solon.ai.harness;

import features.ai.harness.i18n.HarnessFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.mount.Mount;
import org.noear.solon.ai.mount.MountType;
import org.noear.solon.ai.mount.source.InMemoryMountSource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 扩展在 onAttach 里增删挂载：构建期总是可以（含 runtimeMutable=false），构建完成后受 runtimeMutable 约束
 */
class HarnessEngineExtensionMountTest {
    @TempDir
    Path workspace;

    private static Mount mount(String alias) {
        return Mount.builder().alias(alias).type(MountType.FILES).source(new InMemoryMountSource()).visible(false).build();
    }

    static class Owner extends AbsHarnessExtension {
        @Override
        public void onAttach(HarnessEngine engine) {
            engine.addMount(mount("@owned"));
        }

        @Override
        public void onDetach(HarnessEngine engine) {
            if (engine.isClosed() == false) {
                engine.removeMount("@owned");
            }
        }
    }

    @Test
    void extensionAddsMountDuringBuildEvenWhenLocked() {
        HarnessEngine e = HarnessFixtures.builder(workspace)
                .runtimeMutable(false)
                .extensionAdd(new Owner())
                .build();

        assertTrue(e.hasMount("@owned"));
        // 构建完成后封口：运行期不能再增删
        assertThrows(IllegalStateException.class, () -> e.addMount(mount("@late")));
        assertThrows(IllegalStateException.class, () -> e.removeMount("@owned"));
        assertFalse(e.hasMount("@late"));
        assertTrue(e.hasMount("@owned"));

        e.shutdown(); // 关闭期的清理不抛出
    }

    @Test
    void removeExtensionDropsItsMount() {
        Owner owner = new Owner();
        HarnessEngine e = HarnessFixtures.builder(workspace).extensionAdd(owner).build();
        assertTrue(e.hasMount("@owned"));
        e.removeExtension(owner);
        assertFalse(e.hasMount("@owned"));
    }
}
