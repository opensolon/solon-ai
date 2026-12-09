package features.ai.core;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.CacheControl;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.chat.ChatSession;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.message.MessageOrigin;
import org.noear.solon.ai.chat.message.MessageProtocolState;
import org.noear.solon.ai.chat.message.MessageSemanticHasher;
import org.noear.solon.ai.chat.message.ProtocolStateReplay;
import org.noear.solon.ai.chat.tool.ToolCallIdNormalizer;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 切换方言的核心支撑：产生者、按产生者筛选协议状态、调用 id 规范化、按会话的缓存键
 */
public class DialectSwitchSupportTest {

    static ChatConfig cfg(String provider, String apiUrl, String model) {
        ChatConfig config = new ChatConfig();
        config.setProvider(provider);
        config.setApiUrl(apiUrl);
        config.setModel(model);
        return config;
    }

    // ------------------------------------------------------------ MessageOrigin

    @Test
    public void originNormalizesEndpointAndComparesCaseInsensitive() {
        MessageOrigin a = MessageOrigin.of("OpenAI", "https://k:s@API.openai.com/v1/chat/completions/?api-key=x#frag", "GPT-4o");
        assertEquals("api.openai.com/v1/chat/completions", a.getEndpoint());
        assertEquals(MessageOrigin.Match.SAME_MODEL,
                a.matchWith(MessageOrigin.of("openai", "http://api.openai.com/v1/chat/completions", "gpt-4o")));
        assertEquals(MessageOrigin.Match.SAME_ENDPOINT,
                a.matchWith(MessageOrigin.of("openai", "https://api.openai.com/v1/chat/completions", "gpt-5")));
        assertEquals(MessageOrigin.Match.FOREIGN,
                a.matchWith(MessageOrigin.of("openai", "https://proxy.example.com/v1/chat/completions", "gpt-4o")));
        assertEquals(MessageOrigin.Match.UNKNOWN, a.matchWith(null));
        assertNull(MessageOrigin.of(new ChatConfig()), "未配置模型时无法判断");
    }

    // ------------------------------------------------------------ ProtocolStateReplay

    static AssistantMessage message(MessageOrigin origin) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sig", "S");
        data.put("container", "C");
        Map<String, MessageProtocolState> states = new LinkedHashMap<>();
        states.put("p", new MessageProtocolState(1, data));
        states.put("other", new MessageProtocolState(1, Collections.<String, Object>singletonMap("x", "y")));
        return AssistantMessage.snapshot("t", "th", null, null, null, null, states,
                Collections.<String, Object>singletonMap("app", "v"), origin);
    }

    @Test
    public void replayKeepsSameModelAndUnknownUntouched() {
        ChatConfig a = cfg("p", "https://h/a", "m1");
        List<ChatMessage> same = Arrays.asList(ChatMessage.ofUser("q"), message(MessageOrigin.of(a)));
        assertSame(same, ProtocolStateReplay.filter(same, a, "p", null));

        List<ChatMessage> legacy = Arrays.asList(ChatMessage.ofUser("q"), message(null));
        assertSame(legacy, ProtocolStateReplay.filter(legacy, cfg("p", "https://h/a", "m2"), "p", null));
    }

    @Test
    public void replayDropsModelScopedKeysOnly() {
        ChatConfig a = cfg("p", "https://h/a", "m1");
        AssistantMessage original = message(MessageOrigin.of(a));
        List<ChatMessage> history = Arrays.asList(ChatMessage.ofUser("q"), original);

        List<ChatMessage> sameEndpoint = ProtocolStateReplay.filter(history, cfg("p", "https://h/a", "m2"), "p",
                Collections.singletonList("container"));
        assertNotSame(history, sameEndpoint);
        assertSame(history.get(0), sameEndpoint.get(0), "未改动的消息原样复用");
        AssistantMessage copy = (AssistantMessage) sameEndpoint.get(1);
        assertEquals(Collections.singletonMap("container", "C"), copy.getProtocolState("p").getData());
        assertTrue(MessageSemanticHasher.matches(copy, copy.getProtocolState("p")), "语义未变，摘要仍匹配");
        assertEquals("y", copy.getProtocolState("other").getData().get("x"), "其他协议的状态不动");
        assertEquals("v", copy.getMetadata().get("app"));
        assertEquals(original.getOrigin(), copy.getOrigin());
        assertEquals("th", copy.getThinking());

        AssistantMessage foreign = (AssistantMessage) ProtocolStateReplay.filter(history,
                cfg("q", "https://other/a", "m1"), "p", Collections.singletonList("container")).get(1);
        assertTrue(foreign.getProtocolState("p").getData().isEmpty(), "不同端点：保留空状态，避免方言转读旧字段");

        assertEquals("S", original.getProtocolState("p").getData().get("sig"), "不修改传入的消息");
    }

    // ------------------------------------------------------------ ToolCallIdNormalizer

    @Test
    public void normalizerKeepsCompliantAndPairsResults() {
        ToolCallIdNormalizer ids = new ToolCallIdNormalizer(true, 64, true);
        ids.beginCalls();
        assertEquals("call_ok-1", ids.call("call_ok-1", "s"));
        String kimi = ids.call("functions.get:0", "s");
        assertTrue(kimi.matches("^[a-zA-Z0-9_-]{1,64}$"), kimi);
        assertEquals("call_ok-1", ids.result("call_ok-1"));
        assertEquals(kimi, ids.result("functions.get:0"));
    }

    @Test
    public void normalizerFillsMissingDeterministically() {
        ToolCallIdNormalizer first = new ToolCallIdNormalizer(false, 40, true);
        first.beginCalls();
        String generated = first.call(null, "seed:0");
        assertEquals(generated, first.result("get_weather"), "缺 id 的结果按顺序配给补齐的调用");

        ToolCallIdNormalizer again = new ToolCallIdNormalizer(false, 40, true);
        again.beginCalls();
        assertEquals(generated, again.call(null, "seed:0"), "同样的内容生成同样的 id");
        again.beginCalls();
        assertNotEquals(generated, again.call(null, "seed:0"), "内容相同的第二条消息不撞 id");
    }

    @Test
    public void normalizerTruncatesWithoutCollision() {
        ToolCallIdNormalizer ids = new ToolCallIdNormalizer(true, 64, true);
        String a = ids.normalize("a:b");
        String b = ids.normalize("a.b");
        assertNotEquals(a, b);
        String longId = ids.normalize(repeat('x', 500));
        assertEquals(64, longId.length());
        assertNull(new ToolCallIdNormalizer(false, 0, false).call(null, "s"), "不要求补齐时保持缺失");
    }

    // ------------------------------------------------------------ CacheControl

    static Map<String, Object> ctx(String sessionId, String affinity) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (sessionId != null) map.put(ChatSession.ATTR_SESSIONID, sessionId);
        if (affinity != null) map.put(CacheControl.ATTR_CACHE_AFFINITY, affinity);
        return map;
    }

    @Test
    public void cacheKeyResolvesPerSession() {
        CacheControl cc = CacheControl.ofPromptKey("app:{session}");
        String s1 = CacheControl.resolvePromptCacheKey(cc, ctx("s1", null), false);
        assertTrue(s1.startsWith("app:") && s1.contains("s1") == false, "替换为摘要，不暴露原始会话标识: " + s1);
        assertEquals(s1, CacheControl.resolvePromptCacheKey(cc, ctx("s1", null), false));
        assertNotEquals(s1, CacheControl.resolvePromptCacheKey(cc, ctx("s2", null), false));
        assertEquals(s1, CacheControl.resolvePromptCacheKey(cc, ctx("child", "s1"), false), "子代理沿用父会话的亲和标识");
        assertEquals("app:{session}", cc.getPromptCacheKey(), "不修改原对象");

        assertEquals("fixed", CacheControl.resolvePromptCacheKey(CacheControl.ofPromptKey("fixed"), ctx("s1", null), true),
                "显式配置的缓存键优先");
    }

    @Test
    public void cacheKeyDefaultsBySessionOnlyWhenAsked() {
        CacheControl anthropicStyle = CacheControl.ofEphemeral();
        String def = CacheControl.resolvePromptCacheKey(anthropicStyle, ctx("s1", null), true);
        assertNotNull(def);
        assertEquals(16, def.length());
        assertEquals(def, CacheControl.resolvePromptCacheKey(null, ctx("child", "s1"), true));
        assertNull(CacheControl.resolvePromptCacheKey(anthropicStyle, ctx("s1", null), false));
        assertNull(CacheControl.resolvePromptCacheKey(null, null, true), "没有会话时不发送");
    }

    static String repeat(char c, int n) {
        StringBuilder buf = new StringBuilder(n);
        for (int i = 0; i < n; i++) buf.append(c);
        return buf.toString();
    }
}
