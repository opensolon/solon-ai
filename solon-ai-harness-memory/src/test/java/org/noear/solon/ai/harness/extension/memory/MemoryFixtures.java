package org.noear.solon.ai.harness.extension.memory;

import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.harness.HarnessEngine;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 记忆扩展用例的测试替身（假模型的引擎、可注入字段的轨迹；反射只用于构造私有结构）
 */
final class MemoryFixtures {
    private MemoryFixtures() {
    }

    /** 假模型（不可达地址）：只装配请求，不实际调用 */
    static HarnessEngine.Builder builder(Path workspace) {
        Map<String, AgentSession> sessions = new ConcurrentHashMap<>();
        ChatConfig model = new ChatConfig();
        model.setName("fake");
        model.setModel("fake-model");
        model.setApiUrl("http://localhost:1/v1");
        model.setApiKey("test");
        return HarnessEngine.of(workspace.toString(), null)
                .modelAdd(model)
                .defaultModel("fake")
                .sessionProvider((id, parentId, create) -> create
                        ? sessions.computeIfAbsent(id, InMemoryAgentSession::of)
                        : sessions.get(id));
    }

    /** 会话 s1 上的轨迹：原始提示词与工作记忆（工作记忆是原始消息的副本） */
    static ReActTrace trace(Prompt original) throws Exception {
        ReActTrace trace = new ReActTrace();
        set(trace, "options", new ReActOptions((ChatModel) null));
        set(trace, "originalPrompt", original);
        set(trace, "workingMemory", Prompt.of(new ArrayList<>(original.getMessages())));
        set(trace, "session", InMemoryAgentSession.of("s1"));
        return trace;
    }

    static void set(Object target, String field, Object value) throws Exception {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(field);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(field);
    }
}
