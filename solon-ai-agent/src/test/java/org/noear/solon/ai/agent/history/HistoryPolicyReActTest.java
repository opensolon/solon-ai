package org.noear.solon.ai.agent.history;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.snack4.ONode;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.AgentTrace;
import org.noear.solon.ai.agent.react.ReActAgent;
import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.agent.session.FileAgentSession;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.annotation.ToolMapping;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.tool.AbsToolProvider;
import org.noear.solon.annotation.Param;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 会话历史策略：端到端（本地假模型，记录每次请求的 messages）
 */
public class HistoryPolicyReActTest {
    private HttpServer server;
    private String apiUrl;
    private final Deque<String> replies = new ArrayDeque<>();
    private final List<ONode> requests = new ArrayList<>();

    @BeforeEach
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handle);
        server.start();
        apiUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
    }

    @AfterEach
    public void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private synchronized void handle(HttpExchange exchange) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (InputStream in = exchange.getRequestBody()) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) {
                buf.write(b, 0, n);
            }
        }
        requests.add(ONode.ofJson(new String(buf.toByteArray(), StandardCharsets.UTF_8)));

        String reply = replies.isEmpty() ? text("done") : replies.poll();
        byte[] body = reply.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static String text(String content) {
        return "{\"id\":\"x\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":"
                + ONode.ofBean(content).toJson() + "},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";
    }

    private static String toolCall(String id, String name, String argsJson) {
        return "{\"id\":\"x\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,"
                + "\"tool_calls\":[{\"id\":\"" + id + "\",\"type\":\"function\",\"function\":{\"name\":\"" + name + "\",\"arguments\":"
                + ONode.ofBean(argsJson).toJson() + "}}]},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";
    }

    private ReActAgent agent(HistoryPolicy policy) {
        ReActAgent.Builder builder = ReActAgent.of(ChatModel.of(apiUrl).apiKey("sk-test").model("gpt-test").build())
                .name("history_agent")
                .sessionWindowSize(12)
                .defaultToolAdd(new WeatherTools());
        if (policy != null) {
            builder.historyPolicy(policy);
        }
        return builder.build();
    }

    /** 第一轮：一次工具调用 + 最终答复 */
    private void firstRound(ReActAgent agent, AgentSession session) throws Throwable {
        replies.add(toolCall("call_1", "get_weather", "{\"city\":\"杭州\"}"));
        replies.add(text("杭州晴"));
        agent.prompt("杭州天气？").session(session).call();
    }

    private ONode lastRequestMessages() {
        return requests.get(requests.size() - 1).get("messages");
    }

    private static List<String> roles(ONode messages) {
        List<String> list = new ArrayList<>();
        for (ONode m : messages.getArray()) {
            list.add(m.get("role").getString());
        }
        return list;
    }

    /** 会话里出现过的各轮（含已回退的 extra）都没有旁路日志 */
    private static boolean journalEmpty(AgentSession session, String... extraRunIds) {
        Set<String> runIds = new HashSet<>(Arrays.asList(extraRunIds));
        for (ChatMessage m : session.getMessages()) {
            Object rid = m.getMetadata().get(AgentTrace.META_RUN_ID);
            if (rid != null) {
                runIds.add(rid.toString());
            }
        }
        for (String rid : runIds) {
            if (session.getRunJournal().load(rid).isEmpty() == false) {
                return false;
            }
        }
        return true;
    }

    private static String allText(ONode messages) {
        return messages.toJson();
    }

    @Test
    public void finalOnlyByDefaultReplaysNoProcessAndRecordsNothing() throws Throwable {
        ReActAgent agent = agent(null);
        InMemoryAgentSession session = InMemoryAgentSession.of("s1");

        firstRound(agent, session);
        replies.add(text("好的"));
        agent.prompt("那明天呢？").session(session).call();

        ONode msgs = lastRequestMessages();
        assertEquals(Arrays.asList("system", "user", "assistant", "user"), roles(msgs));
        assertFalse(allText(msgs).contains("tool_calls"));
        assertFalse(allText(msgs).contains("<tool-log"));

        //缺省只记结论：无旁路日志、无工具记录
        assertTrue(journalEmpty(session));
        for (ChatMessage m : session.getMessages()) {
            assertFalse(m.getMetadata().containsKey(HistoryRecorder.META_DIGEST));
            assertFalse(m.getMetadata().containsKey(HistoryRecorder.META_JOURNAL));
        }
        //主消息流只有用户消息与最终答复
        assertEquals(4, session.getMessages().size());
    }

    /** 跑三轮（窗口 3 会落在答复上），返回每轮请求的 messages */
    private List<String> threeRounds(HistoryPolicy policy, String sessionId) throws Throwable {
        ReActAgent.Builder builder = ReActAgent.of(ChatModel.of(apiUrl).apiKey("sk-test").model("gpt-test").build())
                .name("history_agent")
                .sessionWindowSize(3)
                .defaultToolAdd(new WeatherTools());
        if (policy != null) {
            builder.historyPolicy(policy);
        }
        ReActAgent agent = builder.build();
        InMemoryAgentSession session = InMemoryAgentSession.of(sessionId);

        List<String> out = new ArrayList<>();
        firstRound(agent, session);
        out.add(lastRequestMessages().toJson());
        replies.add(text("明天多云"));
        agent.prompt("那明天呢？").session(session).call();
        out.add(lastRequestMessages().toJson());
        replies.add(text("后天小雨"));
        agent.prompt("后天呢？").session(session).call();
        out.add(lastRequestMessages().toJson());
        return out;
    }

    @Test
    public void wrappedFinalPolicyEqualsDefault() throws Throwable {
        //包一层 finalOnly 的自定义策略与缺省策略走同一个加载入口：发给模型的请求逐字节一致
        HistoryPolicy wrapped = new HistoryPolicy() {
            @Override
            public HistoryLevel requiredLevel() {
                return HistoryPolicies.finalOnly().requiredLevel();
            }

            @Override
            public List<ChatMessage> load(HistoryLoadContext ctx) {
                return HistoryPolicies.finalOnly().load(ctx);
            }
        };

        List<String> byDefault = threeRounds(null, "w1");
        List<String> byWrapper = threeRounds(wrapped, "w2");
        assertEquals(byDefault, byWrapper);

        //第三轮：往轮 4 条、窗口 3 落在答复上，起点退到用户消息（不以没有提问的答复开头）
        ONode third = ONode.ofJson(byDefault.get(2));
        assertEquals(Arrays.asList("system", "user", "assistant", "user", "assistant", "user"), roles(third));
        assertEquals("杭州天气？", third.get(1).get("content").getString());
    }

    @Test
    public void fullReplaysPreviousToolProcess() throws Throwable {
        ReActAgent agent = agent(HistoryPolicies.full());
        InMemoryAgentSession session = InMemoryAgentSession.of("s2");

        firstRound(agent, session);
        //主消息流格式不变
        assertEquals(2, session.getMessages().size());
        AssistantMessage fin = (AssistantMessage) session.getMessages().get(1);
        //提交标记记的是本轮日志的估算 token（加载时先按它算预算）
        assertTrue(((Number) fin.getMetadata().get(HistoryRecorder.META_JOURNAL)).longValue() > 0);
        assertTrue(String.valueOf(fin.getMetadata().get(HistoryRecorder.META_DIGEST)).contains("get_weather"));

        replies.add(text("好的"));
        agent.prompt("那明天呢？").session(session).call();

        ONode msgs = lastRequestMessages();
        assertEquals(Arrays.asList("system", "user", "assistant", "tool", "assistant", "user"), roles(msgs));
        assertEquals("call_1", msgs.get(2).get("tool_calls").get(0).get("id").getString());
        assertEquals("call_1", msgs.get(3).get("tool_call_id").getString());
        assertTrue(msgs.get(3).get("content").getString().contains("杭州"));
        assertEquals("杭州晴", msgs.get(4).get("content").getString());
    }

    @Test
    public void digestAppendsToolLogToFinal() throws Throwable {
        ReActAgent agent = agent(HistoryPolicies.digest());
        InMemoryAgentSession session = InMemoryAgentSession.of("s3");

        firstRound(agent, session);
        //只需工具记录：不写旁路日志
        assertTrue(journalEmpty(session));

        replies.add(text("好的"));
        agent.prompt("那明天呢？").session(session).call();

        ONode msgs = lastRequestMessages();
        assertEquals(Arrays.asList("system", "user", "assistant", "user"), roles(msgs));
        String finalText = msgs.get(2).get("content").getString();
        assertTrue(finalText.startsWith("杭州晴"));
        assertTrue(finalText.contains("<tool-log"));
        assertTrue(finalText.contains("get_weather"));
    }

    @Test
    public void perRequestOverrideDoesNotLeakIntoNextRound() throws Throwable {
        ReActAgent agent = agent(null);
        InMemoryAgentSession session = InMemoryAgentSession.of("s4");

        replies.add(toolCall("call_1", "get_weather", "{\"city\":\"杭州\"}"));
        replies.add(text("杭州晴"));
        agent.prompt("杭州天气？").session(session)
                .options(o -> o.historyPolicy(HistoryPolicies.full()))
                .call();

        //第二轮不带覆盖：回到缺省 finalOnly
        replies.add(text("好的"));
        agent.prompt("那明天呢？").session(session).call();
        assertEquals(Arrays.asList("system", "user", "assistant", "user"), roles(lastRequestMessages()));

        //第三轮再显式要 full：第一轮的过程已记录，可以回放
        replies.add(text("好的"));
        agent.prompt("后天呢？").session(session)
                .options(o -> o.historyPolicy(HistoryPolicies.full()))
                .call();
        assertTrue(roles(lastRequestMessages()).contains("tool"));
    }

    @Test
    public void orphanJournalIsIgnored() throws Throwable {
        ReActAgent agent = agent(HistoryPolicies.full());
        InMemoryAgentSession session = InMemoryAgentSession.of("s6");

        firstRound(agent, session);

        //模拟崩溃：只写了旁路日志、主消息流没有该轮的最终答复
        AssistantMessage call = new AssistantMessage("", "", null, null);
        session.getRunJournal().append("ghost", Collections.singletonList(call));
        ChatMessage ghostUser = ChatMessage.ofUser("幽灵问题");
        ghostUser.addMetadata(AgentTrace.META_RUN_ID, "ghost");
        session.addMessage(ghostUser);

        replies.add(text("好的"));
        agent.prompt("那明天呢？").session(session).call();
        ONode msgs = lastRequestMessages();
        //第一轮完整回放；幽灵轮只有用户消息
        assertEquals(Arrays.asList("system", "user", "assistant", "tool", "assistant", "user", "user"), roles(msgs));
    }

    @Test
    public void fileSessionReplaysAfterReloadAndCopiesForFork(@TempDir File dir) throws Throwable {
        ReActAgent agent = agent(HistoryPolicies.tiered());
        FileAgentSession session = new FileAgentSession("f1", dir.getAbsolutePath());
        firstRound(agent, session);

        File journalDir = new File(dir, "f1.journal");
        assertTrue(journalDir.isDirectory());

        //重新加载（模拟重启）
        FileAgentSession reloaded = new FileAgentSession("f1", dir.getAbsolutePath());
        replies.add(text("好的"));
        agent.prompt("那明天呢？").session(reloaded).call();
        assertTrue(roles(lastRequestMessages()).contains("tool"));

        //分叉：复制主消息流 + 旁路日志
        File forkDir = new File(dir, "fork");
        forkDir.mkdirs();
        java.nio.file.Files.copy(new File(dir, "f1.messages.ndjson").toPath(), new File(forkDir, "f2.messages.ndjson").toPath());
        FileAgentSession.copyRunJournal(dir.getAbsolutePath(), "f1", forkDir.getAbsolutePath(), "f2");
        assertTrue(new File(forkDir, "f2.journal").isDirectory());
        FileAgentSession forked = new FileAgentSession("f2", forkDir.getAbsolutePath());
        replies.add(text("好的"));
        agent.prompt("后天呢？").session(forked).call();
        assertTrue(roles(lastRequestMessages()).contains("tool"));

        //清空会话连带清掉旁路日志
        reloaded.clear();
        assertFalse(journalDir.exists());
    }

    @Test
    public void historyBudgetFollowsAttachedCompressionThreshold() throws Throwable {
        //压缩阈值很小（只覆盖阈值，不做压缩）：历史预算按它算，上一轮整轮被丢弃
        ContextCompressionInterceptor tiny = new ContextCompressionInterceptor() {
            @Override
            public int getTokenThreshold(ChatModel model) {
                return 10;
            }

            @Override
            public void onReasonStart(ReActTrace trace, StringBuilder systemPromptBuf) {
            }

            @Override
            public boolean onReasonRetry(ReActTrace trace, Throwable error, int attempt, String systemPrompt) {
                return false;
            }
        };

        ReActAgent agent = ReActAgent.of(ChatModel.of(apiUrl).apiKey("sk-test").model("gpt-test").build())
                .name("history_agent")
                .sessionWindowSize(12)
                .defaultToolAdd(new WeatherTools())
                .defaultInterceptorAdd(tiny)
                .historyPolicy(HistoryPolicies.full())
                .build();
        InMemoryAgentSession session = InMemoryAgentSession.of("budget");
        firstRound(agent, session);

        replies.add(text("好的"));
        agent.prompt("那明天呢？").session(session).call();
        assertEquals(Arrays.asList("system", "user"), roles(lastRequestMessages()));

        //缺省口径（没挂压缩）：完整回放
        ReActAgent normal = agent(HistoryPolicies.full());
        InMemoryAgentSession s2 = InMemoryAgentSession.of("budget2");
        firstRound(normal, s2);
        replies.add(text("好的"));
        normal.prompt("那明天呢？").session(s2).call();
        assertTrue(roles(lastRequestMessages()).contains("tool"));
    }

    @Test
    public void rewindLeavesOrphanJournalThatIsIgnored() throws Throwable {
        ReActAgent agent = agent(HistoryPolicies.full());
        InMemoryAgentSession session = InMemoryAgentSession.of("s7");
        firstRound(agent, session);
        String firstRunId = session.getMessages().get(1).getMetadata().get(AgentTrace.META_RUN_ID).toString();
        assertFalse(session.getRunJournal().load(firstRunId).isEmpty());

        //回退掉第一轮
        session.removeLatestMessage(2);
        assertTrue(session.getMessages().isEmpty());

        replies.add(text("好的"));
        agent.prompt("新问题").session(session).call();
        //孤立日志还在，但主消息流里没有它的提交标记，不会被回放
        assertFalse(session.getRunJournal().load(firstRunId).isEmpty());
        assertEquals(Arrays.asList("system", "user"), roles(lastRequestMessages()));
    }

    public static class WeatherTools extends AbsToolProvider {
        @ToolMapping(description = "根据城市名查询实时天气")
        public String get_weather(@Param(description = "城市名称") String city) {
            return city + "：晴，25 度";
        }
    }
}
