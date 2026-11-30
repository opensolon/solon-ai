package org.noear.solon.ai.talents.cli;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.mount.MountManager;
import org.noear.solon.core.util.JavaUtil;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * macOS 下给命令里的 JVM 注入 {@code -Dapple.awt.UIElement=true}（避免 Java 进程抢走激活、把全屏界面切到桌面）。
 */
public class MacJavaToolOptionsTest {

    private static final String OPTION = "-Dapple.awt.UIElement=true";

    @Test
    public void emptyInheritedGetsOptionOnly() {
        assertEquals(OPTION, EnvironmentResolver.macJavaToolOptions(null));
        assertEquals(OPTION, EnvironmentResolver.macJavaToolOptions(""));
        assertEquals(OPTION, EnvironmentResolver.macJavaToolOptions("   "));
    }

    @Test
    public void inheritedValueIsKeptAndAppended() {
        assertEquals("-Xmx2g -Dfile.encoding=UTF-8 " + OPTION,
                EnvironmentResolver.macJavaToolOptions(" -Xmx2g -Dfile.encoding=UTF-8 "));
    }

    @Test
    public void userDecisionIsRespected() {
        // 用户自己写了 UIElement（含 =false）或 headless：不改
        assertNull(EnvironmentResolver.macJavaToolOptions("-Dapple.awt.UIElement=false"));
        assertNull(EnvironmentResolver.macJavaToolOptions("-Xmx1g -Djava.awt.headless=true"));
    }

    @Test
    public void callerEnvWins() {
        Map<String, String> envs = new HashMap<>();
        envs.put("JAVA_TOOL_OPTIONS", "-Dcaller=1");
        EnvironmentResolver.applyMacJavaToolOptions(envs);
        assertEquals("-Dcaller=1", envs.get("JAVA_TOOL_OPTIONS"));
    }

    @Test
    public void nonMacDoesNothing() {
        assumeTrue(!JavaUtil.IS_MAC, "仅非 macOS 宿主适用");
        Map<String, String> envs = new HashMap<>();
        EnvironmentResolver.applyMacJavaToolOptions(envs);
        assertFalse(envs.containsKey("JAVA_TOOL_OPTIONS"));
    }

    @Test
    public void execCarriesOptionOnMacAndSwitchTurnsItOff() throws Exception {
        assumeTrue(JavaUtil.IS_MAC, "仅 macOS 宿主适用");
        String inherited = System.getenv("JAVA_TOOL_OPTIONS");
        assumeTrue(EnvironmentResolver.macJavaToolOptions(inherited) != null, "宿主已自行设置 UIElement/headless");

        Path workDir = Files.createTempDirectory("cli-mac-java-opts");
        try {
            TerminalTalent talent = new TerminalTalent(new MountManager(workDir.toString()));
            String cmd = "echo \"JTO=[$JAVA_TOOL_OPTIONS]\"";

            CommandResult on = talent.exec(cmd, null, 20000, 4000);
            assertTrue(on.getText().contains(OPTION), on.getText());

            talent.setMacJavaUIElement(false);
            assertFalse(talent.isMacJavaUIElement());
            CommandResult off = talent.exec(cmd, null, 20000, 4000);
            assertFalse(off.getText().contains(OPTION), off.getText());

            // null 不改当前值
            talent.setMacJavaUIElement(null);
            assertFalse(talent.isMacJavaUIElement());
        } finally {
            Files.deleteIfExists(workDir);
        }
    }
}
