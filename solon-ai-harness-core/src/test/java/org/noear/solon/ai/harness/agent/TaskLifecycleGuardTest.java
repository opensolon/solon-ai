package org.noear.solon.ai.harness.agent;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 委派调用生命周期的结构守卫：启动、停止、正常结束的判定只在 {@link TaskRunState} 的锁里完成。
 *
 * <p>停止相关的缺陷（父代理停止时子任务没跟着停、/clear 后子会话被写回）都出在判定分散：
 * 多处各自锁 plan、各自读写几个布尔值。本测试防止回到那种写法。</p>
 */
class TaskLifecycleGuardTest {
    private static final Path AGENT = Paths.get("src/main/java/org/noear/solon/ai/harness/agent");

    /** 去掉注释，只看代码 */
    private static String code(String src) {
        return src.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
    }

    @Test
    void taskTalentDoesNotLockPlanForLifecycle() throws IOException {
        String src = code(new String(Files.readAllBytes(AGENT.resolve("TaskTalent.java")), StandardCharsets.UTF_8));
        assertFalse(src.matches("(?s).*synchronized\\s*\\(\\s*(task\\.)?plan\\b.*"),
                "生命周期判定改用 TaskRunState 的方法，不要在 TaskTalent 里锁 plan");
    }
}
