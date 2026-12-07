package org.noear.solon.ai.harness.extension.goal;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.noear.snack4.ONode;
import org.noear.solon.ai.agent.AgentSession;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.harness.HarnessEngine;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 手动运行的 ProgramInbox 对照切片。只打到 loopback 上的 OpenAI 兼容模型端点；
 * GoalRuntime.runRound 及其各版本缺省执行者保持原样，不注入自定义 executor。
 */
@Tag("perf")
@EnabledIfSystemProperty(named = "programInbox.perf", matches = "true")
class GoalProgramComparisonTest {
    @TempDir
    Path workspace;

    @Test
    void threeRoundsAndSmallBatchThroughput() throws Exception {
        try (LocalModel model = new LocalModel()) {
            Map<String, AgentSession> sessions = new ConcurrentHashMap<>();
            HarnessEngine engine = HarnessEngine.of(workspace.toString(), workspace.resolve("home").toString())
                    .sessionProvider((id, parent, create) -> create ? sessions.computeIfAbsent(id, InMemoryAgentSession::of) : sessions.get(id))
                    .modelAdd(model.config())
                    .defaultModel("comparison")
                    .extensionAdd(GoalExtension.builder().jobManager(null).build())
                    .build();
            try {
                GoalRuntime runtime = engine.getExtension(GoalExtension.class).get().getGoalRuntime();
                AgentSession session = engine.getSession("comparison-single");
                Goal goal = runtime.attach(session, "Make incremental progress", 0, 0, 0);
                long started = System.nanoTime();
                for (int i = 0; i < 3; i++) {
                    runtime.runRound(session);
                }
                long threeRoundNanos = System.nanoTime() - started;
                assertEquals(3, goal.getCurrentIteration());
                assertEquals(3, model.requests.get());
                assertEquals(3L * LocalModel.TOKENS, goal.getConsumedTokens());

                // 先用相同的真实路径预热 JIT，再在同一 JVM 内测五个 1,000 会话样本。
                final int warmup = 1000;
                for (int i = 0; i < warmup; i++) {
                    runOne(runtime, engine, "comparison-warmup-" + i);
                }
                final int batch = 1000;
                long[] samples = new long[5];
                for (int sample = 0; sample < samples.length; sample++) {
                    started = System.nanoTime();
                    for (int i = 0; i < batch; i++) {
                        runOne(runtime, engine, "comparison-batch-" + sample + "-" + i);
                    }
                    samples[sample] = System.nanoTime() - started;
                }
                assertEquals(3 + warmup + batch * samples.length, model.requests.get());
                System.out.println("programInbox.perf rounds=3 tokens=" + goal.getConsumedTokens()
                        + " requests=3 elapsedMs=" + millis(threeRoundNanos)
                        + " warmupSessions=" + warmup + " batchSessions=" + batch
                        + " samplesMs=" + java.util.Arrays.toString(java.util.Arrays.stream(samples).map(GoalProgramComparisonTest::millis).toArray()));
            } finally {
                engine.shutdown();
            }
        }
    }

    @Test
    @Timeout(120)
    void concurrentHeadlessGoalThroughput() throws Exception {
        final int concurrency = 16;
        final int sessionCount = 1000;
        final int rounds = 10;
        ExecutorService callers = Executors.newFixedThreadPool(concurrency);
        try (LocalModel model = new LocalModel(concurrency)) {
            Map<String, AgentSession> sessions = new ConcurrentHashMap<>();
            HarnessEngine engine = HarnessEngine.of(workspace.toString(), workspace.resolve("home").toString())
                    .sessionProvider((id, parent, create) -> create ? sessions.computeIfAbsent(id, InMemoryAgentSession::of) : sessions.get(id))
                    .modelAdd(model.config())
                    .defaultModel("comparison")
                    .extensionAdd(GoalExtension.builder().jobManager(null).build())
                    .build();
            try {
                GoalRuntime runtime = engine.getExtension(GoalExtension.class).get().getGoalRuntime();
                for (int i = 0; i < 3; i++) {
                    runBatch(engine, runtime, model, callers, concurrency, 32, rounds, "warmup-" + i);
                }
                model.peakRequests.set(0);
                long elapsed = runBatch(engine, runtime, model, callers, concurrency, sessionCount, rounds, "measured");
                assertTrue(model.peakRequests.get() > 1, "本地模型必须处理重叠请求，而非串行模拟并发");
                System.out.printf("programInbox.concurrent sessions=%d roundsPerSession=%d callers=%d requests=%d tokens=%d peakHttp=%d elapsedMs=%d%n",
                        sessionCount, rounds, concurrency, sessionCount * rounds, sessionCount * rounds * LocalModel.TOKENS,
                        model.peakRequests.get(), millis(elapsed));
            } finally {
                callers.shutdownNow();
                engine.shutdown();
            }
        } finally {
            callers.shutdownNow();
        }
    }

    private static long runBatch(HarnessEngine engine, GoalRuntime runtime, LocalModel model, ExecutorService callers,
                                 int concurrency, int sessionCount, int rounds, String prefix) throws Exception {
        List<AgentSession> sessions = new ArrayList<>();
        List<Goal> goals = new ArrayList<>();
        for (int i = 0; i < sessionCount; i++) {
            AgentSession session = engine.getSession(prefix + '-' + i);
            sessions.add(session);
            goals.add(runtime.attach(session, "Make incremental progress", 0, 0, 0));
        }
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger next = new AtomicInteger();
        List<Future<?>> work = new ArrayList<>();
        for (int i = 0; i < concurrency; i++) {
            work.add(callers.submit(() -> {
                go.await();
                int index;
                while ((index = next.getAndIncrement()) < sessionCount) {
                    for (int round = 1; round <= rounds; round++) {
                        runtime.runRound(sessions.get(index));
                        assertEquals(round, goals.get(index).getCurrentIteration(), sessions.get(index).getSessionId());
                    }
                }
                return null;
            }));
        }
        int before = model.requests.get();
        long start = System.nanoTime();
        go.countDown();
        for (Future<?> future : work) {
            future.get(90, TimeUnit.SECONDS);
        }
        long elapsed = System.nanoTime() - start;
        assertEquals(sessionCount * rounds, model.requests.get() - before);
        for (Goal goal : goals) {
            assertEquals(rounds * LocalModel.TOKENS, goal.getConsumedTokens());
        }
        return elapsed;
    }

    private static void runOne(GoalRuntime runtime, HarnessEngine engine, String id) {
        AgentSession session = engine.getSession(id);
        Goal goal = runtime.attach(session, "Make incremental progress", 0, 0, 0);
        runtime.runRound(session);
        assertEquals(1, goal.getCurrentIteration());
        assertEquals(LocalModel.TOKENS, goal.getConsumedTokens());
    }

    private static long millis(long nanos) {
        return nanos / 1_000_000L;
    }

    private static final class LocalModel implements AutoCloseable {
        static final long TOKENS = 17L;
        final AtomicInteger requests = new AtomicInteger();
        final AtomicInteger activeRequests = new AtomicInteger();
        final AtomicInteger peakRequests = new AtomicInteger();
        final HttpServer server;
        final ExecutorService executor;

        LocalModel() throws Exception {
            this(1);
        }

        LocalModel(int threads) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            executor = Executors.newFixedThreadPool(threads);
            server.setExecutor(executor);
            server.createContext("/v1/chat/completions", exchange -> {
                peakRequests.accumulateAndGet(activeRequests.incrementAndGet(), Math::max);
                try {
                    requests.incrementAndGet();
                    Map<String, Object> response = new LinkedHashMap<>();
                    response.put("id", "local-comparison");
                    response.put("object", "chat.completion");
                    Map<String, Object> choice = new LinkedHashMap<>();
                    choice.put("index", 0);
                    choice.put("finish_reason", "stop");
                    Map<String, Object> message = new LinkedHashMap<>();
                    message.put("role", "assistant");
                    message.put("content", "progress");
                    choice.put("message", message);
                    response.put("choices", Collections.singletonList(choice));
                    Map<String, Long> usage = new LinkedHashMap<>();
                    usage.put("prompt_tokens", TOKENS);
                    usage.put("completion_tokens", 0L);
                    usage.put("total_tokens", TOKENS);
                    response.put("usage", usage);
                    byte[] body = ONode.serialize(response).getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                } finally {
                    exchange.close();
                    activeRequests.decrementAndGet();
                }
            });
            server.start();
        }

        ChatConfig config() {
            ChatConfig config = new ChatConfig();
            config.setName("comparison");
            config.setModel("local");
            config.setApiKey("local-test-only");
            config.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
            return config;
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
