package features.ai.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.agent.AgentDefinition;
import org.noear.solon.ai.harness.agent.GenerateTalent;
import org.noear.solon.ai.harness.agent.SessionAgents;
import org.noear.solon.ai.harness.i18n.HarnessI18n;
import org.noear.solon.ai.harness.i18n.HarnessI18nKeys;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * generate 撞名的提示契约：只新建、不覆盖（全局与会话级都不覆盖），
 * 提示与系统指令里的清单同口径——清单里有的引导直接调用，不在清单里的（隐藏 / 停用 / 禁用）只能换名、不透露定义内容。
 */
class GenerateConflictTest {
    @TempDir
    Path workspace;

    private final Map<String, AgentSession> sessions = new ConcurrentHashMap<>();

    private HarnessEngine engine() {
        return HarnessEngine.of(workspace.toString(), workspace.resolve("home").toString())
                .disallowedAgentsAdd("blocked")
                .sessionProvider((id, parentId, c) -> c ? sessions.computeIfAbsent(id, InMemoryAgentSession::of) : sessions.get(id))
                .build();
    }

    private AgentSession session(String id) {
        return sessions.computeIfAbsent(id, InMemoryAgentSession::of);
    }

    private static String exists(String name, String description) {
        return "ERROR: " + HarnessI18n.fmt(null, HarnessI18nKeys.GENERATE_ERROR_EXISTS, "name", name, "description", description);
    }

    private static String nameTaken(String name) {
        return "ERROR: " + HarnessI18n.fmt(null, HarnessI18nKeys.GENERATE_ERROR_NAME_TAKEN, "name", name);
    }

    @Test
    void successHintUsesTheRealTaskParameterNames() {
        HarnessEngine engine = engine();
        session("s1");

        String ok = new GenerateTalent(engine).generate("helper", "d", "sp", null, null, false, null, "s1", null).getContent();
        assertTrue(ok.startsWith("[OK]"), ok);
        assertTrue(ok.contains("task(agent_name=\"helper\""), ok);
        assertFalse(ok.contains("task(name="), ok);
    }

    @Test
    void listedGlobalNameGuidesDirectCallAndIsNeverOverwritten() throws Exception {
        HarnessEngine engine = engine();
        session("s1");
        session("s2");
        GenerateTalent gen = new GenerateTalent(engine);

        assertTrue(gen.generate("reviewer", "code reviewer", "sp-old", null, null, true, null, "s1", null).getContent().startsWith("[OK]"));
        String agentPath = engine.getHarnessAgents() + "reviewer.md";
        String before = engine.getWorkspaceSource().readStringOrNull(agentPath);
        assertNotNull(before);

        for (boolean save : new boolean[]{true, false}) {
            String r = gen.generate("reviewer", "other", "sp-new", null, null, save, null, "s2", null).getContent();
            assertEquals(exists("reviewer", "code reviewer"), r, "附现有职能，引导直接调用");
        }

        assertEquals(before, engine.getWorkspaceSource().readStringOrNull(agentPath), "定义文件不变");
        assertEquals("sp-old", engine.getAgentManager().getAgent("reviewer").getSystemPrompt(), "注册表不变");
        assertTrue(SessionAgents.names(sessions.get("s2")).isEmpty(), "不建会话级同名");
    }

    @Test
    void listedBuiltinGuidesDirectCallButMainIsReserved() {
        HarnessEngine engine = engine();
        session("s1");
        GenerateTalent gen = new GenerateTalent(engine);

        String explore = gen.generate("explore", "d", "x", null, null, true, null, "s1", null).getContent();
        // 清单里的内置代理：按「已存在」引导直接调用，而不是报保留名（职能取内置描述，这里只比对职能之前的部分）
        String head = exists("explore", "\u0000");
        assertTrue(explore.startsWith(head.substring(0, head.indexOf('\u0000'))), explore);

        String main = gen.generate(AgentDefinition.AGENT_MAIN, "d", "x", null, null, false, null, "s1", null).getContent();
        assertEquals("ERROR: " + HarnessI18n.fmt(null, HarnessI18nKeys.GENERATE_ERROR_RESERVED, "name", "main"), main);
    }

    @Test
    void unlistedNamesAreOnlyTakenWithoutLeakingDefinitions() {
        HarnessEngine engine = engine();
        session("s1");
        GenerateTalent gen = new GenerateTalent(engine);

        engine.getAgentManager().addAgentIfAbsent(AgentDefinition.builder()
                .name("h1").description("secret-hidden").hidden(true).build());
        engine.getAgentManager().addAgentIfAbsent(AgentDefinition.builder()
                .name("d1").description("secret-disabled").metadata(m -> m.setEnabled(false)).build());

        for (String name : new String[]{"h1", "d1", "blocked"}) {
            for (boolean save : new boolean[]{true, false}) {
                String r = gen.generate(name, "d", "x", null, null, save, null, "s1", null).getContent();
                assertEquals(nameTaken(name), r);
                assertFalse(r.contains("secret-"), r);
            }
        }
    }

    @Test
    void globalCreateIsRejectedWhenThisSessionHasTheSameName() throws Exception {
        HarnessEngine engine = engine();
        session("s1");
        GenerateTalent gen = new GenerateTalent(engine);

        assertTrue(gen.generate("a1", "session role", "sp", null, null, false, null, "s1", null).getContent().startsWith("[OK]"));

        // 否则新建的全局代理在本会话里会被会话级同名遮蔽，task 调到的仍是旧的
        String r = gen.generate("a1", "d", "sp", null, null, true, null, "s1", null).getContent();
        assertEquals(exists("a1", "session role"), r);
        assertFalse(engine.getAgentManager().hasAgent("a1"));
        assertFalse(engine.getWorkspaceSource().exists(engine.getHarnessAgents() + "a1.md"));
    }

    @Test
    void sessionDuplicateAndLimitAreReportedSeparately() {
        HarnessEngine engine = engine();
        session("s1");
        GenerateTalent gen = new GenerateTalent(engine);

        assertTrue(gen.generate("f0", "first", "sp", null, null, false, null, "s1", null).getContent().startsWith("[OK]"));
        String dup = gen.generate("f0", "first", "sp", null, null, false, null, "s1", null).getContent();
        assertEquals(exists("f0", "first"), dup);

        for (int i = 1; i < SessionAgents.MAX_PER_SESSION; i++) {
            assertTrue(gen.generate("f" + i, "d", "sp", null, null, false, null, "s1", null).getContent().startsWith("[OK]"));
        }
        String full = gen.generate("f-more", "d", "sp", null, null, false, null, "s1", null).getContent();
        assertEquals("ERROR: " + HarnessI18n.fmt(null, HarnessI18nKeys.GENERATE_ERROR_SESSION_FULL,
                "max", SessionAgents.MAX_PER_SESSION), full);
    }

    @Test
    void longDescriptionIsCollapsedAndCapped() {
        HarnessEngine engine = engine();
        session("s1");
        GenerateTalent gen = new GenerateTalent(engine);

        StringBuilder desc = new StringBuilder("line1\n\n  line2 ");
        for (int i = 0; i < 300; i++) {
            desc.append('x');
        }
        assertTrue(gen.generate("long1", desc.toString(), "sp", null, null, false, null, "s1", null).getContent().startsWith("[OK]"));

        String r = gen.generate("long1", "d", "sp", null, null, false, null, "s1", null).getContent();
        assertTrue(r.contains("line1 line2 x"), r);
        assertTrue(r.contains("..."), r);
        StringBuilder tail = new StringBuilder();
        for (int i = 0; i < 250; i++) {
            tail.append('x');
        }
        assertFalse(r.contains(tail), "超长部分不进提示");
    }
}
