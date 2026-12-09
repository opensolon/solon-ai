package features.ai.dialect;

import org.junit.jupiter.api.Test;
import org.noear.snack4.ONode;
import org.noear.solon.ai.chat.ChatAccumulator;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.chat.ChatOptions;
import org.noear.solon.ai.chat.ChatRequest;
import org.noear.solon.ai.chat.ChatSession;
import org.noear.solon.ai.chat.dialect.ChatDialect;
import org.noear.solon.ai.chat.event.ChatStreamContextDefault;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.MessageOrigin;
import org.noear.solon.ai.chat.message.MessageProtocolState;
import org.noear.solon.ai.chat.session.InMemoryChatSession;
import org.noear.solon.ai.chat.tool.ToolCall;
import org.noear.solon.ai.llm.dialect.anthropic.AnthropicChatDialect;
import org.noear.solon.ai.llm.dialect.dashscope.DashscopeChatDialect;
import org.noear.solon.ai.llm.dialect.gemini.GeminiInteractionsDialect;
import org.noear.solon.ai.llm.dialect.gemini.GeminiChatDialect;
import org.noear.solon.ai.llm.dialect.gemini.GeminiMessageStateSupport;
import org.noear.solon.ai.llm.dialect.openai.OpenaiChatDialect;
import org.noear.solon.ai.llm.dialect.openai.OpenaiResponsesDialect;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 一个对话里切换方言、端点或模型：历史里只对原模型有效的协议数据不得回放给新目标，
 * 工具调用 id 要符合目标规范并与结果一一对应；同一模型时请求字节不变。
 */
public class DialectSwitchCompatTest {
    static final String ANTHROPIC_URL = "https://api.anthropic.com/v1/messages";
    static final String RESPONSES_URL = "https://api.openai.com/v1/responses";
    static final String GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/models";
    static final Pattern ANTHROPIC_ID = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");

    static ChatConfig cfg(String provider, String apiUrl, String model) {
        ChatConfig config = new ChatConfig();
        config.setProvider(provider);
        config.setApiUrl(apiUrl);
        config.setModel(model);
        return config;
    }

    static MessageOrigin origin(ChatConfig config) {
        return MessageOrigin.of(config);
    }

    static AssistantMessage assistant(String text, String thinking, List<ToolCall> calls,
                                      String protocol, MessageProtocolState state, MessageOrigin origin) {
        Map<String, MessageProtocolState> states = null;
        if (protocol != null) {
            states = new LinkedHashMap<>();
            states.put(protocol, state);
        }
        return AssistantMessage.snapshot(text, thinking, calls, null, null, null, states, null, origin);
    }

    static ToolCall call(String id, String name) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("city", "beijing");
        return new ToolCall("0", id, name, "{\"city\":\"beijing\"}", args);
    }

    static String build(ChatDialect dialect, ChatConfig config, List<ChatMessage> messages) {
        return dialect.buildRequestJson(config, ChatOptions.of(), messages, false).toJson();
    }

    // ------------------------------------------------------------ 产生者

    @Test
    public void accumulatorStampsOriginFromRequestConfig() {
        ChatConfig config = cfg("openai", "https://user:pw@API.openai.com/v1/chat/completions/?key=secret", "GPT-4o");
        OpenaiChatDialect dialect = OpenaiChatDialect.getInstance();
        ChatRequest req = new ChatRequest(config, dialect, ChatOptions.of(),
                InMemoryChatSession.builder().build(), null, null, false);
        ChatAccumulator acc = new ChatAccumulator(req, false);
        dialect.parseResponseJson(ChatStreamContextDefault.ofNoEmit(config, acc),
                "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}");

        MessageOrigin origin = acc.snapshotTerminal().getMessage().getOrigin();
        assertNotNull(origin);
        assertEquals("openai", origin.getProvider());
        assertEquals("api.openai.com/v1/chat/completions", origin.getEndpoint(), "不保存协议头、用户信息与查询参数");
        assertEquals("gpt-4o", origin.getModel());
    }

    @Test
    public void originUnknownWithoutConfiguredModel() {
        OpenaiChatDialect dialect = OpenaiChatDialect.getInstance();
        ChatRequest req = new ChatRequest(new ChatConfig(), dialect, ChatOptions.of(),
                InMemoryChatSession.builder().build(), null, null, false);
        ChatAccumulator acc = new ChatAccumulator(req, false);
        dialect.parseResponseJson(ChatStreamContextDefault.ofNoEmit(new ChatConfig(), acc),
                "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}");
        assertEquals(null, acc.snapshotTerminal().getMessage().getOrigin(), "未配置模型时无法判断产生者，按旧数据处理");
    }

    @Test
    public void originSurvivesJsonRoundTrip() {
        ChatConfig a = cfg("anthropic", ANTHROPIC_URL, "claude-a");
        AssistantMessage message = assistant("hi", "", null, null, null, origin(a));
        ChatMessage restored = ChatMessage.fromJson(ChatMessage.toJson(message));
        assertEquals(origin(a), ((AssistantMessage) restored).getOrigin());
    }

    // ------------------------------------------------------------ Anthropic

    static AssistantMessage anthropicMessage(MessageOrigin origin) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("thinkingSignature", "SIG_A");
        Map<String, Object> container = new LinkedHashMap<>();
        container.put("id", "cntr_1");
        data.put("anthropicContainer", container);
        return assistant("", "plan", Collections.singletonList(call("toolu_01", "get_weather")),
                "anthropic.messages", new MessageProtocolState(1, data), origin);
    }

    static List<ChatMessage> anthropicHistory(AssistantMessage assistant) {
        return Arrays.asList(ChatMessage.ofUser("weather?"), assistant,
                ChatMessage.ofTool("sunny", "get_weather", "toolu_01"));
    }

    @Test
    public void anthropicSignatureOnlyForSameModel_containerForSameEndpoint() {
        ChatConfig a = cfg("anthropic", ANTHROPIC_URL, "claude-a");
        ChatConfig b = cfg("anthropic", ANTHROPIC_URL, "claude-b");
        ChatConfig other = cfg("deepseek", "https://api.deepseek.com/anthropic/v1/messages", "deepseek-chat");
        List<ChatMessage> history = anthropicHistory(anthropicMessage(origin(a)));
        AnthropicChatDialect dialect = AnthropicChatDialect.getInstance();

        String same = build(dialect, a, history);
        assertTrue(same.contains("SIG_A"), same);
        assertTrue(same.contains("cntr_1"), same);

        String otherModel = build(dialect, b, history);
        assertFalse(otherModel.contains("SIG_A"), otherModel);
        assertTrue(otherModel.contains("cntr_1"), "同一端点保留容器: " + otherModel);

        String otherEndpoint = build(dialect, other, history);
        assertFalse(otherEndpoint.contains("SIG_A"), otherEndpoint);
        assertFalse(otherEndpoint.contains("cntr_1"), otherEndpoint);
    }

    @Test
    public void sameModelBytesEqualLegacyNoOrigin() {
        ChatConfig a = cfg("anthropic", ANTHROPIC_URL, "claude-a");
        AnthropicChatDialect dialect = AnthropicChatDialect.getInstance();
        assertEquals(build(dialect, a, anthropicHistory(anthropicMessage(null))),
                build(dialect, a, anthropicHistory(anthropicMessage(origin(a)))),
                "同一模型时与没有产生者（改动前）的请求逐字节相同");
    }

    @Test
    public void filteringDoesNotMutateHistory() {
        ChatConfig a = cfg("anthropic", ANTHROPIC_URL, "claude-a");
        ChatConfig b = cfg("anthropic", ANTHROPIC_URL, "claude-b");
        AssistantMessage message = anthropicMessage(origin(a));
        List<ChatMessage> history = anthropicHistory(message);
        build(AnthropicChatDialect.getInstance(), b, history);

        assertEquals("SIG_A", message.getProtocolState("anthropic.messages").getData().get("thinkingSignature"));
        assertTrue(build(AnthropicChatDialect.getInstance(), a, history).contains("SIG_A"));
    }

    // ------------------------------------------------------------ OpenAI Responses

    static AssistantMessage responsesMessage(MessageOrigin origin) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reasoning_item_id", "rs_1");
        data.put("reasoning_encrypted_content", "ENC_1");
        data.put("phase", "final_answer");
        return assistant("done", "thought", null, "openai.responses", new MessageProtocolState(1, data), origin);
    }

    @Test
    public void responsesReasoningOnlyForSameModel() {
        ChatConfig a = cfg("openai-responses", RESPONSES_URL, "gpt-a");
        ChatConfig b = cfg("openai-responses", RESPONSES_URL, "gpt-b");
        List<ChatMessage> history = Arrays.asList(ChatMessage.ofUser("q"), responsesMessage(origin(a)), ChatMessage.ofUser("next"));
        OpenaiResponsesDialect dialect = OpenaiResponsesDialect.getInstance();

        String same = build(dialect, a, history);
        assertTrue(same.contains("rs_1") && same.contains("ENC_1"), same);

        String otherModel = build(dialect, b, history);
        assertFalse(otherModel.contains("rs_1") || otherModel.contains("ENC_1"), otherModel);
        assertTrue(otherModel.contains("final_answer"), "phase 属于端点级: " + otherModel);
    }

    @Test
    public void foreignReasoningNotSentAsIdlessItemToOfficialResponses() {
        ChatConfig deepseekChat = cfg("deepseek", "https://api.deepseek.com/chat/completions", "deepseek-reasoner");
        AssistantMessage fromChat = assistant("answer", "deep thought", null, null, null, origin(deepseekChat));
        List<ChatMessage> history = Arrays.asList(ChatMessage.ofUser("q"), fromChat, ChatMessage.ofUser("next"));
        OpenaiResponsesDialect dialect = OpenaiResponsesDialect.getInstance();

        ONode official = dialect.buildRequestJson(cfg("openai-responses", RESPONSES_URL, "gpt-5"),
                ChatOptions.of(), history, false);
        for (ONode item : official.get("input").getArray()) {
            assertNotEquals("reasoning", item.get("type").getString(), official.toJson());
        }

        String deepseek = build(dialect, cfg("deepseek", "https://api.deepseek.com/v1/responses", "deepseek-reasoner"), history);
        assertTrue(deepseek.contains("deep thought"), "DeepSeek 接受无 id 的 reasoning_text: " + deepseek);

        String legacy = build(dialect, cfg("openai-responses", RESPONSES_URL, "gpt-5"),
                Arrays.asList(ChatMessage.ofUser("q"), assistant("answer", "deep thought", null, null, null, null),
                        ChatMessage.ofUser("next")));
        assertTrue(legacy.contains("deep thought"), "产生者未知（旧数据）保持原行为: " + legacy);
    }

    // ------------------------------------------------------------ Gemini

    static AssistantMessage geminiMessage(MessageOrigin origin) {
        ToolCall c = call("call_g1", "get_weather");
        return assistant("", "", Collections.singletonList(c), GeminiMessageStateSupport.GENERATE_CONTENT_PROTOCOL_ID,
                GeminiMessageStateSupport.createSignatureState(c, 0, "GSIG_1"), origin);
    }

    @Test
    public void geminiSignatureOnlyForSameModel_placeholderOtherwise() {
        ChatConfig a = cfg("gemini", GEMINI_URL, "gemini-3-pro-preview");
        ChatConfig b = cfg("gemini", GEMINI_URL, "gemini-3-flash-preview");
        List<ChatMessage> history = Arrays.asList(ChatMessage.ofUser("q"), geminiMessage(origin(a)),
                ChatMessage.ofTool("{\"t\":1}", "get_weather", "call_g1"));
        GeminiChatDialect dialect = GeminiChatDialect.getInstance();

        String same = build(dialect, a, history);
        assertTrue(same.contains("GSIG_1"), same);

        String other = build(dialect, b, history);
        assertFalse(other.contains("GSIG_1"), other);
        assertTrue(other.contains("skip_thought_signature_validator"), "Gemini 3 外来调用补占位签名: " + other);

        String gemini25 = build(dialect, cfg("gemini", GEMINI_URL, "gemini-2.5-pro"), history);
        assertFalse(gemini25.contains("skip_thought_signature_validator"), "Gemini 2.5 不需要签名: " + gemini25);
    }

    @Test
    public void geminiInteractionsPlaceholderForForeignCalls() {
        ChatConfig a = cfg("gemini", GEMINI_URL, "gemini-3-pro-preview");
        ChatConfig claude = cfg("anthropic", ANTHROPIC_URL, "claude-a");
        List<ChatMessage> foreign = Arrays.asList(ChatMessage.ofUser("q"),
                assistant("", "", Collections.singletonList(call("toolu_1", "get_weather")), null, null, origin(claude)),
                ChatMessage.ofTool("{\"t\":1}", "get_weather", "toolu_1"));
        GeminiInteractionsDialect dialect = GeminiInteractionsDialect.getInstance();

        ONode root = dialect.buildRequestJson(a, ChatOptions.of(), foreign, false);
        String signature = null;
        for (ONode step : root.get("input").getArray()) {
            if ("function_call".equals(step.get("type").getString())) {
                signature = step.get("signature").getString();
            }
        }
        assertEquals("skip_thought_signature_validator", signature, root.toJson());

        String gemini25 = build(dialect, cfg("gemini", GEMINI_URL, "gemini-2.5-pro"), foreign);
        assertFalse(gemini25.contains("skip_thought_signature_validator"), gemini25);
    }

    // ------------------------------------------------------------ 工具调用 id

    static List<ChatMessage> kimiHistory(String id) {
        ChatConfig kimi = cfg("moonshot", "https://api.moonshot.cn/v1/chat/completions", "kimi-k2");
        return new ArrayList<>(Arrays.asList(ChatMessage.ofUser("weather?"),
                assistant("", "", Collections.singletonList(call(id, "get_weather")), null, null, origin(kimi)),
                ChatMessage.ofTool("sunny", "get_weather", id),
                ChatMessage.ofUser("thanks")));
    }

    static Set<String> anthropicIds(ONode root, String type, String field) {
        Set<String> ids = new LinkedHashSet<>();
        for (ONode msg : root.get("messages").getArray()) {
            if (msg.get("content").isArray()) {
                for (ONode block : msg.get("content").getArray()) {
                    if (type.equals(block.get("type").getString())) {
                        ids.add(block.get(field).getString());
                    }
                }
            }
        }
        return ids;
    }

    @Test
    public void anthropicNormalizesForeignToolCallIds() {
        AnthropicChatDialect dialect = AnthropicChatDialect.getInstance();
        ChatConfig a = cfg("anthropic", ANTHROPIC_URL, "claude-a");

        for (String id : Arrays.asList("functions.get_weather:0", repeat('x', 80) + "|" + repeat('y', 300))) {
            ONode root = dialect.buildRequestJson(a, ChatOptions.of(), kimiHistory(id), false);
            Set<String> uses = anthropicIds(root, "tool_use", "id");
            Set<String> results = anthropicIds(root, "tool_result", "tool_use_id");
            assertEquals(1, uses.size(), root.toJson());
            String normalized = uses.iterator().next();
            assertTrue(ANTHROPIC_ID.matcher(normalized).matches(), normalized);
            assertEquals(uses, results, "调用与结果的 id 一致");

            assertEquals(root.toJson(), dialect.buildRequestJson(a, ChatOptions.of(), kimiHistory(id), false).toJson(),
                    "同一段历史每次映射成同样的 id");
        }

        ONode distinct = dialect.buildRequestJson(a, ChatOptions.of(), mergedHistories("a:b", "a.b"), false);
        assertEquals(2, anthropicIds(distinct, "tool_use", "id").size(), "清洗后撞名的两个 id 仍然不同: " + distinct.toJson());
    }

    static List<ChatMessage> mergedHistories(String id1, String id2) {
        List<ChatMessage> list = new ArrayList<>(kimiHistory(id1));
        list.addAll(kimiHistory(id2));
        return list;
    }

    @Test
    public void compliantIdsUntouched() {
        AnthropicChatDialect dialect = AnthropicChatDialect.getInstance();
        ONode root = dialect.buildRequestJson(cfg("anthropic", ANTHROPIC_URL, "claude-a"), ChatOptions.of(),
                kimiHistory("call_abc-123"), false);
        assertEquals(Collections.singleton("call_abc-123"), anthropicIds(root, "tool_use", "id"));
    }

    @Test
    public void openaiChatFillsMissingToolCallIds() {
        ChatConfig gemini = cfg("gemini", GEMINI_URL, "gemini-2.5-pro");
        List<ChatMessage> history = Arrays.asList(ChatMessage.ofUser("weather?"),
                assistant("", "", Collections.singletonList(call(null, "get_weather")), null, null, origin(gemini)),
                ChatMessage.ofTool("sunny", "get_weather", "get_weather"),
                ChatMessage.ofUser("thanks"));
        OpenaiChatDialect dialect = OpenaiChatDialect.getInstance();
        ChatConfig target = cfg("openai", "https://api.openai.com/v1/chat/completions", "gpt-4o");

        ONode root = dialect.buildRequestJson(target, ChatOptions.of(), history, false);
        String callId = null;
        String resultId = null;
        for (ONode msg : root.get("messages").getArray()) {
            if (msg.hasKey("tool_calls")) {
                callId = msg.get("tool_calls").get(0).get("id").getString();
            }
            if ("tool".equals(msg.get("role").getString())) {
                resultId = msg.get("tool_call_id").getString();
            }
        }
        assertNotNull(callId, root.toJson());
        assertTrue(callId.length() <= 40, callId);
        assertEquals(callId, resultId, root.toJson());
        assertEquals(root.toJson(), dialect.buildRequestJson(target, ChatOptions.of(), history, false).toJson());
    }

    static List<ChatMessage> idlessHistory() {
        ChatConfig gemini = cfg("gemini", GEMINI_URL, "gemini-2.5-pro");
        return Arrays.asList(ChatMessage.ofUser("weather?"),
                assistant("", "", Collections.singletonList(call(null, "get_weather")), null, null, origin(gemini)),
                ChatMessage.ofTool("sunny", "get_weather", "get_weather"),
                ChatMessage.ofUser("thanks"));
    }

    static void assertCallAndResultPaired(ONode messages) {
        String callId = null;
        String resultId = null;
        for (ONode msg : messages.getArray()) {
            if (msg.hasKey("tool_calls")) {
                callId = msg.get("tool_calls").get(0).get("id").getString();
            }
            if ("tool".equals(msg.get("role").getString())) {
                resultId = msg.get("tool_call_id").getString();
            }
        }
        assertNotNull(callId, messages.toJson());
        assertEquals(callId, resultId, messages.toJson());
    }

    @Test
    public void compatibleEndpointsFillMissingToolCallIds() {
        ChatConfig deepseek = cfg("deepseek", "https://api.deepseek.com/chat/completions", "deepseek-chat");
        ONode root = OpenaiChatDialect.getInstance().buildRequestJson(deepseek, ChatOptions.of(), idlessHistory(), false);
        assertCallAndResultPaired(root.get("messages"));

        ChatConfig qwen = cfg("dashscope", "https://dashscope.aliyuncs.com/api/v1/services/aigc/text-generation/generation", "qwen-max");
        ONode dash = DashscopeChatDialect.getInstance().buildRequestJson(qwen, ChatOptions.of(), idlessHistory(), false);
        assertCallAndResultPaired(dash.get("input").get("messages"));
    }

    @Test
    public void legacyMessagesWithoutOriginKeepIds() {
        ChatConfig target = cfg("openai", "https://api.openai.com/v1/chat/completions", "gpt-4o");
        AssistantMessage legacy = new AssistantMessage("", "", Collections.singletonList(call("call_1", "get_weather")), null);
        ONode root = OpenaiChatDialect.getInstance().buildRequestJson(target, ChatOptions.of(),
                Arrays.asList(ChatMessage.ofUser("q"), legacy, ChatMessage.ofTool("ok", "get_weather", "call_1")), false);
        assertTrue(root.toJson().contains("\"call_1\""), root.toJson());
    }

    // ------------------------------------------------------------ 无签名思考（Anthropic 兼容端点）

    static List<ChatMessage> unsignedThinkingHistory() {
        ChatConfig deepseek = cfg("deepseek", "https://api.deepseek.com/chat/completions", "deepseek-reasoner");
        return Arrays.asList(ChatMessage.ofUser("weather?"),
                assistant("", "need the tool", Collections.singletonList(call("call_1", "get_weather")), null, null, origin(deepseek)),
                ChatMessage.ofTool("sunny", "get_weather", "call_1"));
    }

    static ONode firstAssistantContent(ONode root) {
        for (ONode msg : root.get("messages").getArray()) {
            if ("assistant".equals(msg.get("role").getString())) {
                return msg.get("content");
            }
        }
        return null;
    }

    @Test
    public void unsignedThinkingOnlyForEndpointsThatAcceptIt() {
        AnthropicChatDialect dialect = AnthropicChatDialect.getInstance();

        ONode kimi = dialect.buildRequestJson(cfg("anthropic", "https://api.moonshot.cn/anthropic/v1/messages", "kimi-k2"),
                ChatOptions.of(), unsignedThinkingHistory(), false);
        ONode first = firstAssistantContent(kimi).get(0);
        assertEquals("thinking", first.get("type").getString(), kimi.toJson());
        assertEquals("need the tool", first.get("thinking").getString());
        assertEquals("", first.get("signature").getString());

        String claude = build(dialect, cfg("anthropic", ANTHROPIC_URL, "claude-a"), unsignedThinkingHistory());
        assertFalse(claude.contains("need the tool"), "官方 Claude 要求有效签名: " + claude);

        String deepseek = build(dialect, cfg("anthropic", "https://api.deepseek.com/anthropic/v1/messages", "deepseek-chat"),
                unsignedThinkingHistory());
        assertFalse(deepseek.contains("need the tool"), "DeepSeek 兼容端点遇无签名 thinking 会空响应: " + deepseek);

        ChatOptions forced = ChatOptions.of();
        forced.optionSet("anthropic_thinking_require_signature", false);
        ONode root = dialect.buildRequestJson(cfg("anthropic", "https://gateway.example.com/v1/messages", "x"),
                forced, unsignedThinkingHistory(), false);
        assertEquals("thinking", firstAssistantContent(root).get(0).get("type").getString());
        assertFalse(root.hasKey("anthropic_thinking_require_signature"), "方言本地选项不发送");
    }

    // ------------------------------------------------------------ 缓存键

    static ChatOptions withSession(String sessionId) {
        ChatOptions options = ChatOptions.of();
        options.toolContextPut(ChatSession.ATTR_SESSIONID, sessionId);
        return options;
    }

    @Test
    public void officialOpenAiDefaultsCacheKeyBySession() {
        List<ChatMessage> history = Arrays.asList(ChatMessage.ofUser("q"));
        ChatConfig chat = cfg("openai", "https://api.openai.com/v1/chat/completions", "gpt-4o");
        ChatConfig responses = cfg("openai-responses", RESPONSES_URL, "gpt-5");

        ONode c1 = OpenaiChatDialect.getInstance().buildRequestJson(chat, withSession("s1"), history, false);
        ONode r1 = OpenaiResponsesDialect.getInstance().buildRequestJson(responses, withSession("s1"), history, false);
        String key = c1.get("prompt_cache_key").getString();
        assertNotNull(key, c1.toJson());
        assertEquals(key, r1.get("prompt_cache_key").getString());
        assertFalse(key.contains("s1"));
        assertNotEquals(key, OpenaiChatDialect.getInstance().buildRequestJson(chat, withSession("s2"), history, false)
                .get("prompt_cache_key").getString(), "每个会话一个键");

        ChatConfig deepseek = cfg("deepseek", "https://api.deepseek.com/chat/completions", "deepseek-chat");
        assertFalse(OpenaiChatDialect.getInstance().buildRequestJson(deepseek, withSession("s1"), history, false)
                .hasKey("prompt_cache_key"), "其他兼容服务不缺省发送");

        ChatOptions explicit = withSession("s1");
        explicit.optionSet("prompt_cache_key", "mine");
        assertEquals("mine", OpenaiResponsesDialect.getInstance().buildRequestJson(responses, explicit, history, false)
                .get("prompt_cache_key").getString(), "options 里显式写的优先");
        assertEquals("mine", OpenaiChatDialect.getInstance().buildRequestJson(chat, explicit, history, false)
                .get("prompt_cache_key").getString(), "options 里显式写的优先");
    }

    // ------------------------------------------------------------ reasoning_content 占位（DeepSeek、Kimi）

    /** 历史：gpt-4o 产生、没有思考的工具调用，结果后再有一条带思考的回答 */
    static List<ChatMessage> reasoningHistory() {
        ChatConfig gpt = cfg("openai", "https://api.openai.com/v1/chat/completions", "gpt-4o");
        return Arrays.asList(ChatMessage.ofUser("weather?"),
                assistant("", "", Collections.singletonList(call("call_1", "get_weather")), null, null, origin(gpt)),
                ChatMessage.ofTool("sunny", "get_weather", "call_1"),
                assistant("It is sunny", "read the result", null, null, null, origin(gpt)),
                ChatMessage.ofUser("thanks"));
    }

    static List<ONode> assistantNodes(ONode root) {
        List<ONode> list = new ArrayList<>();
        for (ONode msg : root.get("messages").getArray()) {
            if ("assistant".equals(msg.get("role").getString())) {
                list.add(msg);
            }
        }
        return list;
    }

    @Test
    public void deepseekGetsEmptyReasoningForMessagesWithoutThinking() {
        ChatConfig deepseek = cfg("deepseek", "https://api.deepseek.com/chat/completions", "deepseek-v4-flash");
        ONode root = OpenaiChatDialect.getInstance().buildRequestJson(deepseek, ChatOptions.of(), reasoningHistory(), false);
        List<ONode> assistants = assistantNodes(root);

        assertEquals(2, assistants.size(), root.toJson());
        assertTrue(assistants.get(0).hasKey("reasoning_content"), "没有思考的助手消息也要带字段: " + root.toJson());
        assertEquals("", assistants.get(0).get("reasoning_content").getString());
        assertEquals("read the result", assistants.get(1).get("reasoning_content").getString());
    }

    @Test
    public void kimiReplaysThinkingAndFillsPlaceholder() {
        ChatConfig kimi = cfg("moonshot", "https://api.moonshot.cn/v1/chat/completions", "kimi-k2.6");
        ONode root = OpenaiChatDialect.getInstance().buildRequestJson(kimi, ChatOptions.of(), reasoningHistory(), false);
        List<ONode> assistants = assistantNodes(root);

        assertEquals(2, assistants.size(), root.toJson());
        assertEquals(" ", assistants.get(0).get("reasoning_content").getString(), "Kimi 的工具调用消息必须带字段: " + root.toJson());
        assertEquals("read the result", assistants.get(1).get("reasoning_content").getString(), "历史思考要回传");
    }

    @Test
    public void otherTargetsGetNoReasoningField() {
        ChatConfig gpt = cfg("openai", "https://api.openai.com/v1/chat/completions", "gpt-4o");
        String openai = build(OpenaiChatDialect.getInstance(), gpt, reasoningHistory());
        assertFalse(openai.contains("reasoning_content"), openai);

        ChatConfig openrouter = cfg("openrouter", "https://openrouter.ai/api/v1/chat/completions", "deepseek/deepseek-v4-flash");
        String routed = build(OpenaiChatDialect.getInstance(), openrouter, reasoningHistory());
        assertFalse(routed.contains("reasoning_content"), "OpenRouter 不补占位: " + routed);

        ChatConfig groqKimi = cfg("groq", "https://api.groq.com/openai/v1/chat/completions", "moonshotai/kimi-k2-instruct");
        String groq = build(OpenaiChatDialect.getInstance(), groqKimi, reasoningHistory());
        assertFalse(groq.contains("reasoning_content"), "其他平台托管的 Kimi 不按 Moonshot 处理: " + groq);
    }

    // ------------------------------------------------------------ Gemini 3（OpenAI 兼容端点）占位签名

    static List<ChatMessage> parallelCallHistory() {
        ChatConfig claude = cfg("anthropic", ANTHROPIC_URL, "claude-a");
        return Arrays.asList(ChatMessage.ofUser("weather?"),
                assistant("", "", Arrays.asList(call("call_1", "get_weather"), call("call_2", "get_weather")),
                        null, null, origin(claude)),
                ChatMessage.ofTool("sunny", "get_weather", "call_1"),
                ChatMessage.ofTool("rainy", "get_weather", "call_2"));
    }

    static final String GEMINI_COMPAT_URL = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";

    @Test
    public void gemini3CompatGetsPlaceholderOnFirstCall() {
        ChatConfig gemini3 = cfg("google", GEMINI_COMPAT_URL, "gemini-3-flash-preview");
        ONode root = OpenaiChatDialect.getInstance().buildRequestJson(gemini3, ChatOptions.of(), parallelCallHistory(), false);
        ONode calls = assistantNodes(root).get(0).get("tool_calls");

        assertEquals("skip_thought_signature_validator",
                calls.get(0).get("extra_content").get("google").get("thought_signature").getString(), root.toJson());
        assertFalse(calls.get(1).hasKey("extra_content"), "并行调用只给第一个: " + root.toJson());
        assertEquals(root.toJson(), OpenaiChatDialect.getInstance()
                .buildRequestJson(gemini3, ChatOptions.of(), parallelCallHistory(), false).toJson(), "同一段历史每次相同");
    }

    @Test
    public void noPlaceholderSignatureForOtherTargets() {
        for (ChatConfig target : Arrays.asList(
                cfg("google", GEMINI_COMPAT_URL, "gemini-2.5-pro"),
                cfg("openai", "https://api.openai.com/v1/chat/completions", "gpt-4o"),
                cfg("openrouter", "https://openrouter.ai/api/v1/chat/completions", "google/gemini-3-pro-preview"))) {
            String json = build(OpenaiChatDialect.getInstance(), target, parallelCallHistory());
            assertFalse(json.contains("extra_content"), target.getModel() + ": " + json);
        }
    }

    static String repeat(char c, int n) {
        StringBuilder buf = new StringBuilder(n);
        for (int i = 0; i < n; i++) buf.append(c);
        return buf.toString();
    }
}
