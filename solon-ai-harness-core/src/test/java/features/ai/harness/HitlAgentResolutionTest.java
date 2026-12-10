package features.ai.harness;

import org.noear.solon.ai.harness.session.SessionSelections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.agent.react.intercept.HITLAction;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.InputOutcome;
import org.noear.solon.flow.FlowContext;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * HITL 决策结果中的生效子代理解析。
 *
 * <p>Web 端审批请求通常不携带 selectedAgent（前端只回 callId + action），
 * 若 {@link InputOutcome#getAgentName()} 只回显入参，宿主续流时会错误回落主代理：
 * trace 按代理名分 key，取错代理取不到挂起的 tool_calls，表现为「点了审批但续跑空转」。
 * 取值顺序：入参 → 挂起那一轮实际执行的代理（含重启后的持久副本）→ 会话级选择。</p>
 */
class HitlAgentResolutionTest {
    @TempDir
    Path workspace;

    private HarnessEngine engine() {
        ChatConfig model = new ChatConfig();
        model.setName("fake");
        model.setModel("fake-model");
        model.setApiUrl("http://localhost:1/v1");
        model.setApiKey("test");

        return HarnessEngine.of(workspace.toString(), workspace.resolve("home").toString())
                .sessionProvider((id, parentId, c) -> InMemoryAgentSession.of(id))
                .modelAdd(model)
                .defaultModel("fake")
                .build();
    }

    @Test
    void hitlFallsBackToSessionSelectedAgent() {
        HarnessEngine engine = engine();
        AgentSession session = InMemoryAgentSession.of();
        // 宿主在首轮已把「实际生效代理」写入会话上下文
        SessionSelections.setAgent(session, "coder");

        InputOutcome outcome = engine.handle(HarnessInput.of(session, null)
                .hitl(HITLAction.APPROVE, null));

        assertEquals(InputOutcome.Kind.HITL, outcome.getKind());
        assertEquals("coder", outcome.getAgentName());
    }

    @Test
    void hitlPrefersExplicitAgent() {
        HarnessEngine engine = engine();
        AgentSession session = InMemoryAgentSession.of();
        SessionSelections.setAgent(session, "coder");

        InputOutcome outcome = engine.handle(HarnessInput.of(session, null)
                .selectedAgent("reviewer")
                .hitl(HITLAction.APPROVE, null));

        assertEquals("reviewer", outcome.getAgentName());
    }

    @Test
    void hitlPrefersEffectiveAgentOverSessionSelection() {
        HarnessEngine engine = engine();
        AgentSession session = InMemoryAgentSession.of();
        // 挂起的是 coder 那一轮，之后用户把面板切到了 reviewer
        SessionSelections.setEffectiveAgent(session, "coder");
        SessionSelections.setAgent(session, "reviewer");

        InputOutcome outcome = engine.handle(HarnessInput.of(session, null)
                .hitl(HITLAction.APPROVE, null));

        assertEquals("coder", outcome.getAgentName());
    }

    @Test
    void hitlEffectiveMainIsNotOverriddenBySessionSelection() {
        HarnessEngine engine = engine();
        AgentSession session = InMemoryAgentSession.of();
        // 挂起的是主代理那一轮：main 也是有效记录，不能当作没有再回退到选择
        SessionSelections.setEffectiveAgent(session, "main");
        SessionSelections.setAgent(session, "reviewer");

        InputOutcome outcome = engine.handle(HarnessInput.of(session, null)
                .hitl(HITLAction.APPROVE, null));

        assertEquals("main", outcome.getAgentName());
    }

    @Test
    void hitlAfterMentionUsesMentionedAgent() {
        HarnessEngine engine = engine();
        AgentSession session = InMemoryAgentSession.of();

        // 面板是 main（不带选择），这一轮由 @explore 发起：只装配不开流
        InputOutcome first = engine.handle(HarnessInput.of(session, "@explore 看看目录"));
        assertEquals("explore", first.getAgentName());
        first.discard();

        InputOutcome outcome = engine.handle(HarnessInput.of(session, null)
                .hitl(HITLAction.APPROVE, null));

        assertEquals("explore", outcome.getAgentName());
    }

    @Test
    void hitlUsesPersistedEffectiveAgentAfterRestart() {
        HarnessEngine engine = engine();
        AgentSession session = InMemoryAgentSession.of("s1");
        SessionSelections.setEffectiveAgent(session, "coder");
        SessionSelections.setAgent(session, "reviewer");

        // 模拟重启：只有会话上下文随快照落盘再读回，内存属性丢失
        AgentSession restored = InMemoryAgentSession.of(FlowContext.fromJson(session.getContext().toJson()));
        assertNull(restored.attrs().get(HarnessEngine.ATTR_AGENT_EFFECTIVE));

        InputOutcome outcome = engine.handle(HarnessInput.of(restored, null)
                .hitl(HITLAction.APPROVE, null));

        assertEquals("coder", outcome.getAgentName());
    }

    @Test
    void hitlWithoutAnyAgentStaysNull() {
        HarnessEngine engine = engine();
        AgentSession session = InMemoryAgentSession.of();

        InputOutcome outcome = engine.handle(HarnessInput.of(session, null)
                .hitl(HITLAction.APPROVE, null));

        assertNull(outcome.getAgentName());
    }
}
