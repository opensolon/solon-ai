package org.noear.solon.ai.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.react.ReActAgent;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.chat.ChatConfig;

import java.lang.reflect.Field;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * 运行期修改引擎配置后，已构建的主代理与引擎自建拦截器必须看到新值。
 *
 * <p>主代理懒加载并缓存；这几项只在构建代理时读一次（AgentFactory），
 * 若 setter 只写 options 而不重建主代理，宿主在会话进行中改设置（如 Web 设置页热应用）
 * 会一直沿用旧值直到重启。</p>
 */
class RuntimeConfigEffectTest {

    @TempDir
    Path workspace;

    private HarnessEngine engine() {
        return HarnessEngine.of(workspace.toString(), null)
                .sessionProvider((id, parentId, c) -> InMemoryAgentSession.of(id))
                .modelAdd(model("rt"))
                .defaultModel("rt")
                .build();
    }

    private static ChatConfig model(String name) {
        ChatConfig c = new ChatConfig();
        c.setName(name);
        c.setModel("m-" + name);
        c.setApiUrl("https://example.invalid/v1");
        c.setApiKey("k");
        return c;
    }

    private static ReActOptions mainOptions(HarnessEngine e) {
        ReActAgent agent = e.getMainAgent();
        return agent.getConfig().getDefaultOptions();
    }

    @Test
    void setMaxTurnsAppliesToBuiltMainAgent() {
        HarnessEngine e = engine();
        e.getMainAgent(); // 先构建（会话进行中的常态）

        e.setMaxTurns(7);
        assertEquals(7, mainOptions(e).getMaxTurns());
    }

    @Test
    void setModelRetriesAppliesToBuiltMainAgentAndOwnedCompression() throws Exception {
        HarnessEngine e = engine();
        e.getMainAgent();

        e.setModelRetries(6);
        assertEquals(6, mainOptions(e).getMaxRetries());
        assertEquals(6, compressionRetries(e.getCompressionInterceptor()));
    }

    @Test
    void setModelRetriesDoesNotTouchUserSuppliedCompression() throws Exception {
        ContextCompressionInterceptor custom = new ContextCompressionInterceptor();
        custom.setMaxRetries(1);

        HarnessEngine e = HarnessEngine.of(workspace.toString(), null)
                .sessionProvider((id, parentId, c) -> InMemoryAgentSession.of(id))
                .modelAdd(model("rt"))
                .compressionInterceptor(custom)
                .build();

        e.setModelRetries(6);
        assertSame(custom, e.getCompressionInterceptor());
        // 用户自建的拦截器由用户自行配置，引擎不替用户改
        assertEquals(1, compressionRetries(custom));
    }

    @Test
    void setSessionWindowSizeAppliesToBuiltMainAgent() {
        HarnessEngine e = engine();
        e.getMainAgent();

        e.setSessionWindowSize(5);
        assertEquals(5, mainOptions(e).getSessionWindowSize());
    }

    @Test
    void setSystemPromptAppliesToBuiltMainAgent() {
        HarnessEngine e = engine();
        e.getMainAgent();

        e.setSystemPrompt("RUNTIME-PROMPT-MARKER");
        // 主代理不是内置代理：模板直接返回定义里的原文，与 trace 无关
        assertEquals("RUNTIME-PROMPT-MARKER", mainOptions(e).getSystemPrompt().getSystemPrompt(null));
    }

    private static int compressionRetries(ContextCompressionInterceptor interceptor) throws Exception {
        Field f = ContextCompressionInterceptor.class.getDeclaredField("maxRetries");
        f.setAccessible(true);
        return (Integer) f.get(interceptor);
    }
}
