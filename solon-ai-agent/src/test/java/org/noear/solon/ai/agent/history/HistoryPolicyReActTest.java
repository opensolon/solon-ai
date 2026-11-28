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
import org.noear.solon.ai.chat.message.ToolMessage;
import org.noear.solon.ai.agent.session.SessionRuns;
import org.noear.solon.ai.agent.react.task.ActionTask;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;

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
    public void simpleByDefaultReplaysNoProcessAndRecordsNothing() throws Throwable {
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
    public void wrappedSimplePolicyEqualsDefault() throws Throwable {
        //包一层 simple 的自定义策略与缺省策略走同一个加载入口：发给模型的请求逐字节一致
        HistoryPolicy wrapped = new HistoryPolicy() {
            @Override
            public HistoryLevel requiredLevel() {
                return HistoryPolicies.simple().requiredLevel();
            }

            @Override
            public List<ChatMessage> load(HistoryLoadContext ctx) {
                return HistoryPolicies.simple().load(ctx);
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

        //第二轮不带覆盖：回到缺省 simple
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

    @Test
    public void cancelDuringToolsRecordsUnknownAndNotExecutedResults() throws Throwable {
        //同一批两个调用：第一个执行中被停止，第二个不再执行；两者都要有结果，且不再发起推理、不写最终答复
        CountDownLatch entered = new CountDownLatch(1);
        SlowTools slow = new SlowTools(entered);
        ReActAgent agent = ReActAgent.of(ChatModel.of(apiUrl).apiKey("sk-test").model("gpt-test").build())
                .name("history_agent")
                .sessionWindowSize(12)
                .defaultToolAdd(slow)
                .historyPolicy(HistoryPolicies.full())
                .build();
        InMemoryAgentSession session = InMemoryAgentSession.of("cx");

        replies.add("{\"id\":\"x\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,"
                + "\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"slow_op\",\"arguments\":\"{\\\"n\\\":1}\"}},"
                + "{\"id\":\"c2\",\"type\":\"function\",\"function\":{\"name\":\"slow_op\",\"arguments\":\"{\\\"n\\\":2}\"}}]},"
                + "\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}");

        CountDownLatch ended = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            try {
                agent.prompt("跑两个慢操作").session(session).call();
            } catch (Throwable ignored) {
            } finally {
                ended.countDown();
            }
        });
        worker.start();

        assertTrue(entered.await(10, TimeUnit.SECONDS), "工具未进入");
        int requestsBefore = requests.size();
        assertTrue(SessionRuns.cancelAll(session));
        assertTrue(ended.await(10, TimeUnit.SECONDS), "取消后未结束");

        assertEquals(1, slow.calls.get(), "第二个调用不应执行");
        assertEquals(requestsBefore, requests.size(), "取消后不应再发起推理");
        //主消息流：只有提问（收尾答复由中断方写）
        assertEquals(1, session.getMessages().size(), String.valueOf(session.getMessages()));

        String runId = session.getMessages().get(0).getMetadata().get(AgentTrace.META_RUN_ID).toString();
        List<ChatMessage> journal = session.getRunJournal().load(runId);
        List<String> results = new ArrayList<>();
        for (ChatMessage m : journal) {
            if (m instanceof ToolMessage) {
                results.add(m.getContent());
            }
        }
        assertEquals(2, results.size(), String.valueOf(journal));
        assertTrue(results.get(0).contains(ActionTask.TOOL_INTERRUPTED), results.get(0));
        assertEquals(ActionTask.TOOL_NOT_EXECUTED, results.get(1));
    }

    private ReActAgent slowAgent(AbsToolProvider tools) {
        return ReActAgent.of(ChatModel.of(apiUrl).apiKey("sk-test").model("gpt-test").build())
                .name("history_agent")
                .sessionWindowSize(12)
                .defaultToolAdd(tools)
                .historyPolicy(HistoryPolicies.full())
                .build();
    }

    private static Thread runAsync(ReActAgent agent, AgentSession session, String prompt, CountDownLatch ended) {
        Thread worker = new Thread(() -> {
            try {
                agent.prompt(prompt).session(session).call();
            } catch (Throwable ignored) {
            } finally {
                ended.countDown();
            }
        });
        worker.start();
        return worker;
    }

    @Test
    public void claimWithoutHostClosingWritesClosingAtExit() throws Throwable {
        //宿主停止（claim）却没有补收尾答复（停止时本轮尚未开始，宿主不会把它写到上一轮）：执行线程退出时自己补
        CountDownLatch entered = new CountDownLatch(1);
        SlowTools slow = new SlowTools(entered);
        ReActAgent agent = slowAgent(slow);
        InMemoryAgentSession session = InMemoryAgentSession.of("cl");
        replies.add("{\"id\":\"x\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,"
                + "\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"slow_op\",\"arguments\":\"{\\\"n\\\":1}\"}},"
                + "{\"id\":\"c2\",\"type\":\"function\",\"function\":{\"name\":\"slow_op\",\"arguments\":\"{\\\"n\\\":2}\"}}]},"
                + "\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}");

        CountDownLatch ended = new CountDownLatch(1);
        runAsync(agent, session, "跑两个慢操作", ended);
        assertTrue(entered.await(10, TimeUnit.SECONDS), "工具未进入");
        SessionRuns.Claim claim = SessionRuns.claim(session);
        assertNotNull(claim);
        claim.dispose();
        assertTrue(ended.await(10, TimeUnit.SECONDS), "停止后未结束");

        assertEquals(2, session.getMessages().size(), String.valueOf(session.getMessages()));
        ChatMessage closing = session.getMessages().get(1);
        assertTrue(closing instanceof AssistantMessage);
        assertTrue(HistoryRecorder.isInterrupted(closing));
        assertEquals(session.getMessages().get(0).getMetadata().get(AgentTrace.META_RUN_ID),
                closing.getMetadata().get(AgentTrace.META_RUN_ID));

        //下一轮：回放被中断那轮的两个调用与结果，中断标记并进了本轮的提问（不出现连续两条用户消息）
        replies.add(text("好的"));
        agent.prompt("先别管了，说点别的").session(session).call();
        List<String> roles = roles(lastRequestMessages());
        assertEquals(Arrays.asList("system", "user", "assistant", "tool", "tool", "user"), roles, allText(lastRequestMessages()));
        ONode last = lastRequestMessages().get(roles.size() - 1);
        assertTrue(last.get("content").getString().startsWith(HistoryRecorder.INTERRUPTED_MARKER + "\n\n"), last.toJson());
        assertTrue(last.get("content").getString().endsWith("先别管了，说点别的"), last.toJson());
    }

    @Test
    public void hostClosingWrittenBeforeFirstBatchIsResealedAtExit() throws Throwable {
        //宿主在停线程之前写收尾答复：那时第一批工具还没落盘，工具记录是空的；执行线程退出时按最终状态重新打标记
        CountDownLatch entered = new CountDownLatch(1);
        SlowTools slow = new SlowTools(entered);
        ReActAgent agent = slowAgent(slow);
        InMemoryAgentSession session = InMemoryAgentSession.of("rs");
        replies.add("{\"id\":\"x\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,"
                + "\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"slow_op\",\"arguments\":\"{\\\"n\\\":1}\"}},"
                + "{\"id\":\"c2\",\"type\":\"function\",\"function\":{\"name\":\"slow_op\",\"arguments\":\"{\\\"n\\\":2}\"}}]},"
                + "\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}");

        CountDownLatch ended = new CountDownLatch(1);
        runAsync(agent, session, "跑两个慢操作", ended);
        assertTrue(entered.await(10, TimeUnit.SECONDS), "工具未进入");

        ReActTrace trace = agent.getTrace(session);
        AssistantMessage hostClosing = ChatMessage.ofAssistant("已停止。");
        hostClosing.addMetadata(AgentTrace.META_RUN_ID, trace.getRunId());
        trace.sealHistory(hostClosing);
        assertNull(hostClosing.getMetadata().get(HistoryRecorder.META_DIGEST), "写入时本批尚未完成");
        session.addMessage(hostClosing);
        SessionRuns.claim(session).dispose();
        assertTrue(ended.await(10, TimeUnit.SECONDS), "停止后未结束");

        assertEquals(2, session.getMessages().size(), String.valueOf(session.getMessages()));
        ChatMessage closing = session.getMessages().get(1);
        assertTrue(HistoryRecorder.isInterrupted(closing));
        assertEquals("已停止。", closing.getContent());
        Object digest = closing.getMetadata().get(HistoryRecorder.META_DIGEST);
        assertNotNull(digest, String.valueOf(closing.getMetadata()));
        assertTrue(digest.toString().contains("slow_op"), digest.toString());
    }

    @Test
    public void takenOverRunLeavesNewRunUntouched() throws Throwable {
        //程序停流后会话立即空闲，新一轮开始；旧线程的工具吞掉中断、晚于新一轮才返回：不得再推理，也不得写新一轮的记录
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        StubbornTools tools = new StubbornTools(entered, release);
        ReActAgent agent = slowAgent(tools);
        InMemoryAgentSession session = InMemoryAgentSession.of("tk");
        replies.add(toolCall("c1", "stubborn_op", "{\"n\":1}"));

        CountDownLatch ended = new CountDownLatch(1);
        runAsync(agent, session, "跑一个顽固操作", ended);
        assertTrue(entered.await(10, TimeUnit.SECONDS), "工具未进入");
        assertTrue(SessionRuns.cancelAll(session));
        assertFalse(SessionRuns.isBusy(session), "停止后会话应立即空闲");

        replies.add(text("新一轮的答复"));
        agent.prompt("新问题").session(session).call();
        int requestsAfterNewRun = requests.size();
        List<ChatMessage> afterNewRun = new ArrayList<>(session.getMessages());
        String newRunId = agent.getTrace(session).getRunId();
        int wmAfterNewRun = agent.getTrace(session).getWorkingMemory().getMessages().size();

        release.countDown();
        assertTrue(ended.await(10, TimeUnit.SECONDS), "旧线程未结束");

        assertEquals(requestsAfterNewRun, requests.size(), "旧线程不应再发起推理");
        assertEquals(afterNewRun, session.getMessages(), "旧线程不应再写会话");
        assertEquals(wmAfterNewRun, agent.getTrace(session).getWorkingMemory().getMessages().size(), "旧线程不应写新一轮的工作记忆");
        assertTrue(session.getRunJournal().load(newRunId).isEmpty(), "旧线程的批次不应记到新一轮");
        assertEquals("新一轮的答复", session.getMessages().get(session.getMessages().size() - 1).getContent());
    }

    public static class StubbornTools extends AbsToolProvider {
        final CountDownLatch entered;
        final CountDownLatch release;

        public StubbornTools(CountDownLatch entered, CountDownLatch release) {
            this.entered = entered;
            this.release = release;
        }

        @ToolMapping(description = "一个吞掉中断的慢操作")
        public String stubborn_op(@Param(description = "序号") int n) {
            entered.countDown();
            while (true) {
                try {
                    if (release.await(10, TimeUnit.SECONDS)) {
                        return "done " + n;
                    }
                    return "timeout " + n;
                } catch (InterruptedException ignored) {
                    //吞掉中断（模拟不响应中断的工具）
                }
            }
        }
    }

    public static class SlowTools extends AbsToolProvider {
        final CountDownLatch entered;
        final AtomicInteger calls = new AtomicInteger();

        public SlowTools(CountDownLatch entered) {
            this.entered = entered;
        }

        @ToolMapping(description = "一个很慢的操作")
        public String slow_op(@Param(description = "序号") int n) throws InterruptedException {
            calls.incrementAndGet();
            entered.countDown();
            new CountDownLatch(1).await(10, TimeUnit.SECONDS);
            return "done " + n;
        }
    }

    public static class WeatherTools extends AbsToolProvider {
        @ToolMapping(description = "根据城市名查询实时天气")
        public String get_weather(@Param(description = "城市名称") String city) {
            return city + "：晴，25 度";
        }
    }
}
