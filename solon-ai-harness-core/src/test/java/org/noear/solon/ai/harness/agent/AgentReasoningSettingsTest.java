package org.noear.solon.ai.harness.agent;

import features.ai.harness.i18n.HarnessFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.react.ReActAgent;
import org.noear.solon.ai.agent.react.ReActOptions;
import org.noear.solon.ai.agent.react.ReActOptionsAmend;
import org.noear.solon.ai.agent.react.ReActRequest;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.ai.harness.input.InputOutcome;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 智能体的推理设置：定义里的 {@code effort}（缺省档位），以及委派时思考开关 / 推理强度的传递。
 *
 * <p>委派规则：推理强度——子代理定义了就用它的，否则与父代理同一模型才继承；思考开关——同一模型才继承。
 * 每次启动都「写入或清除」，续跑时从上次复制来的旧值不会残留。</p>
 *
 * <p>TaskPlan / CallContext 是私有结构，经反射调用真实的 preparePlan 与 applyReasoning，不复制产品逻辑。</p>
 */
class AgentReasoningSettingsTest {
    private static final String THINKING = "thinking";
    private static final String EFFORT = "reasoning_effort";

    @TempDir
    Path workspace;

    @Test
    void effortIsNormalized() {
        assertEquals("low", AgentDefinition.normalizeEffort(" LOW "));
        assertEquals("max", AgentDefinition.normalizeEffort("max"));
        // 常见代理定义里的 xhigh：本引擎没有这一档，就近降为 high
        assertEquals("high", AgentDefinition.normalizeEffort("xhigh"));
        assertNull(AgentDefinition.normalizeEffort("auto"));
        assertNull(AgentDefinition.normalizeEffort(""));
        assertNull(AgentDefinition.normalizeEffort("ultra"));

        AgentDefinition def = agent("a", null, "xhigh");
        assertEquals("high", def.getEffort());
        assertTrue(def.getMetadata().hasEffort());
        assertFalse(agent("b", null, "bogus").getMetadata().hasEffort());
        // 写回 front matter 时保留原值
        assertTrue(def.toMarkdown().contains("effort: \"xhigh\"") || def.toMarkdown().contains("effort: xhigh"),
                def.toMarkdown());
    }

    @Test
    void definedEffortIsTheAgentDefault() throws Exception {
        HarnessEngine engine = engine();
        ReActAgent deep = engine.getAgentBuilder(agent("deep", null, "max")).build();
        assertEquals("max", deep.getConfig().getDefaultOptions().getModelOptions().option(EFFORT));

        ReActAgent plain = engine.getAgentBuilder(agent("plain", null, null)).build();
        assertNull(plain.getConfig().getDefaultOptions().getModelOptions().option(EFFORT));
    }

    @Test
    void directChatAppliesDefinedEffortEachNewTurn() throws Exception {
        HarnessEngine engine = engine();
        AgentDefinition deep = agent("deep", null, "high");
        engine.getAgentManager().addAgent(deep);
        AgentSession session = engine.getSession("s1");

        InputOutcome first = engine.handle(HarnessInput.of(session, "one").selectedAgent("deep"));
        assertEquals("high", optionsOf(first).getModelOptions().option(EFFORT));
        ranWith(engine, session, "deep", first);

        // 改了定义：新一轮按新值（请求选项从上一轮复制，只靠代理缺省选项的话旧值会残留）
        deep.getMetadata().setEffort("low");
        InputOutcome second = engine.handle(HarnessInput.of(session, "two").selectedAgent("deep"));
        try {
            assertEquals("low", optionsOf(second).getModelOptions().option(EFFORT));
        } finally {
            second.discard();
        }

        // 主代理没有定义档位：不写
        InputOutcome main = engine.handle(HarnessInput.of(engine.getSession("s2"), "hi"));
        try {
            assertNull(optionsOf(main).getModelOptions().option(EFFORT));
        } finally {
            main.discard();
        }
    }

    @Test
    void delegationInheritsReasoningOnlyOnTheSameModel() throws Throwable {
        HarnessEngine engine = engine();
        engine.getAgentManager().addAgent(agent("plain", null, null));
        engine.getAgentManager().addAgent(agent("other", "other", null));
        engine.getAgentManager().addAgent(agent("deep", null, "max"));
        engine.getAgentManager().addAgent(agent("otherDeep", "other", "low"));
        AgentSession session = engine.getSession("s1");

        // 父代理：fake 模型，关闭思考、推理强度 high
        Object ctx = HarnessFixtures.callContext(parent(engine, "fake", false, "high"));

        // 同一模型：两项都继承
        assertChild(engine, session, ctx, "plain", false, "high");
        // 换了模型：都不传，用模型默认
        assertChild(engine, session, ctx, "other", null, null);
        // 自己定义了档位：档位用自己的；同一模型，思考开关仍继承（关闭优先由方言处理）
        assertChild(engine, session, ctx, "deep", false, "max");
        // 换了模型且自己定义了档位：只有自己的档位
        assertChild(engine, session, ctx, "otherDeep", null, "low");
    }

    @Test
    void delegationClearsStaleReasoningWhenParentHasNone() throws Throwable {
        HarnessEngine engine = engine();
        engine.getAgentManager().addAgent(agent("plain", null, null));
        AgentSession session = engine.getSession("s1");

        Object ctx = HarnessFixtures.callContext(parent(engine, "fake", null, null));

        // 续跑时子代理的选项从上次复制，带着旧值：父代理这次没设置，就要清掉
        ReActOptions child = new ReActOptions((ChatModel) null);
        child.getModelOptions().optionSet(THINKING, true);
        child.getModelOptions().optionSet(EFFORT, "medium");
        applyReasoning(engine, session, ctx, "plain", child);
        assertFalse(child.getModelOptions().options().containsKey(THINKING));
        assertFalse(child.getModelOptions().options().containsKey(EFFORT));
    }

    @Test
    void sameModelComparesByConfigName() {
        HarnessEngine engine = HarnessFixtures.builder(workspace).modelAdd(config("other")).build();
        ChatModel a = engine.getChatModelOrDefault("fake");
        ChatModel b = ChatModel.of(engine.getModelOrNull("fake")).build();
        assertTrue(TaskTalent.isSameModel(a, b));
        assertFalse(TaskTalent.isSameModel(a, engine.getChatModelOrDefault("other")));
        assertFalse(TaskTalent.isSameModel(a, null));
    }

    // ---------------- fixtures ----------------

    private HarnessEngine engine() {
        return HarnessFixtures.builder(workspace).modelAdd(config("other")).build();
    }

    private static ChatConfig config(String name) {
        ChatConfig c = new ChatConfig();
        c.setName(name);
        c.setModel(name + "-model");
        c.setApiUrl("http://localhost:1/v1");
        c.setApiKey("test");
        return c;
    }

    private static AgentDefinition agent(String name, String model, String effort) {
        return AgentDefinition.builder()
                .name(name)
                .description(name)
                .toolsAdd("read")
                .systemPrompt("You are " + name)
                .metadata(md -> {
                    md.setModel(model);
                    md.setEffort(effort);
                })
                .build();
    }

    private static ReActTrace parent(HarnessEngine engine, String model, Boolean thinking, String effort) throws Exception {
        ReActOptions options = new ReActOptions(engine.getChatModelOrDefault(model));
        if (thinking != null) {
            options.getModelOptions().thinking(thinking);
        }
        if (effort != null) {
            options.getModelOptions().reasoning_effort(effort);
        }
        ReActTrace trace = new ReActTrace();
        HarnessFixtures.set(trace, "options", options);
        return trace;
    }

    private static void assertChild(HarnessEngine engine, AgentSession session, Object ctx, String agentName,
                                    Boolean thinking, String effort) throws Throwable {
        ReActOptions child = new ReActOptions((ChatModel) null);
        applyReasoning(engine, session, ctx, agentName, child);
        assertEquals(thinking, child.getModelOptions().option(THINKING), agentName + " thinking");
        assertEquals(effort, child.getModelOptions().option(EFFORT), agentName + " effort");
    }

    private static void applyReasoning(HarnessEngine engine, AgentSession session, Object ctx, String agentName,
                                       ReActOptions child) throws Throwable {
        TaskTalent.TaskPlan plan = (TaskTalent.TaskPlan) HarnessFixtures.invoke(engine.getTaskTalent(), "preparePlan",
                new Class<?>[]{AgentSession.class, TaskTalent.SingleTaskOp.class, String.class, Locale.class},
                session, HarnessFixtures.taskOp(agentName, 1), null, null);
        assertNull(plan.invalidReason, agentName);
        ChatModel childModel = plan.agentBuilder.build().getModel();
        HarnessFixtures.invoke(ctx, "applyReasoning", new Class<?>[]{ReActOptionsAmend.class, String.class, ChatModel.class},
                new ReActOptionsAmend(child), plan.ownEffort, childModel);
    }

    /**
     * 模拟这一轮已经跑过（同一进程内）：该代理的轨迹带着这一轮初始化后的 options
     */
    private static void ranWith(HarnessEngine engine, AgentSession session, String agentName, InputOutcome outcome)
            throws Exception {
        ReActOptions options = optionsOf(outcome);
        ReActTrace trace = new ReActTrace();
        HarnessFixtures.set(trace, "options", options);
        HarnessFixtures.set(trace, "originalPrompt", outcome.getPrompt());
        session.getContext().put(engine.getAgentOrMain(session, agentName).getConfig().getTraceKey(), trace);
        outcome.discard();
    }

    private static ReActOptions optionsOf(InputOutcome outcome) throws Exception {
        ReActRequest request = (ReActRequest) outcome.getRequest();
        Method init = ReActRequest.class.getDeclaredMethod("init");
        init.setAccessible(true);
        init.invoke(request);
        Field f = ReActRequest.class.getDeclaredField("options");
        f.setAccessible(true);
        return (ReActOptions) f.get(request);
    }
}
