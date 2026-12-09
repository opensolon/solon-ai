package features.ai.dialect;

import org.junit.jupiter.api.Test;
import org.noear.snack4.ONode;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.chat.ChatOptions;
import org.noear.solon.ai.chat.dialect.ChatDialect;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.tool.ToolCall;
import org.noear.solon.ai.llm.dialect.anthropic.AnthropicChatDialect;
import org.noear.solon.ai.llm.dialect.dashscope.DashscopeChatDialect;
import org.noear.solon.ai.llm.dialect.gemini.GeminiChatDialect;
import org.noear.solon.ai.llm.dialect.ollama.OllamaChatDialect;
import org.noear.solon.ai.llm.dialect.openai.OpenaiChatDialect;
import org.noear.solon.ai.llm.dialect.openai.OpenaiResponsesDialect;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 请求前缀稳定性（提示词缓存的前提）：同一段历史每次序列化成同样的字节；
 * 追加新消息后，已有消息的序列化结果不变。
 *
 * <p>只用不带协议状态与产生者的通用消息，作为各方言的回归基线（改动前后都必须通过）。</p>
 */
public class DialectPrefixStabilityTest {

    static final class Target {
        final String name;
        final ChatDialect dialect;
        final ChatConfig config;
        final String[] arrayPath;

        Target(String name, ChatDialect dialect, ChatConfig config, String... arrayPath) {
            this.name = name;
            this.dialect = dialect;
            this.config = config;
            this.arrayPath = arrayPath;
        }
    }

    static ChatConfig cfg(String provider, String apiUrl, String model) {
        ChatConfig config = new ChatConfig();
        config.setProvider(provider);
        config.setApiUrl(apiUrl);
        config.setModel(model);
        return config;
    }

    static List<Target> targets() {
        return Arrays.asList(
                new Target("openai-chat", OpenaiChatDialect.getInstance(),
                        cfg("openai", "https://api.openai.com/v1/chat/completions", "gpt-4o"), "messages"),
                new Target("anthropic", AnthropicChatDialect.getInstance(),
                        cfg("anthropic", "https://api.anthropic.com/v1/messages", "claude-sonnet-4-5"), "messages"),
                new Target("openai-responses", OpenaiResponsesDialect.getInstance(),
                        cfg("openai-responses", "https://api.openai.com/v1/responses", "gpt-5"), "input"),
                new Target("gemini", GeminiChatDialect.getInstance(),
                        cfg("gemini", "https://generativelanguage.googleapis.com/v1beta/models", "gemini-2.5-pro"), "contents"),
                new Target("dashscope", DashscopeChatDialect.getInstance(),
                        cfg("dashscope", "https://dashscope.aliyuncs.com/api/v1/services/aigc/text-generation/generation", "qwen-max"),
                        "input", "messages"),
                new Target("ollama", OllamaChatDialect.getInstance(),
                        cfg("ollama", "http://127.0.0.1:11434/api/chat", "qwen3"), "messages"));
    }

    static List<ChatMessage> history() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("city", "beijing");
        ToolCall call = new ToolCall("0", "call_weather_1", "get_weather", "{\"city\":\"beijing\"}", args);

        List<ChatMessage> list = new ArrayList<>();
        list.add(ChatMessage.ofSystem("you are helpful"));
        list.add(ChatMessage.ofUser("weather?"));
        list.add(new AssistantMessage("let me check", "", Collections.singletonList(call), null));
        list.add(ChatMessage.ofTool("sunny", "get_weather", "call_weather_1"));
        list.add(ChatMessage.ofAssistant("it is sunny"));
        return list;
    }

    static ONode array(ONode root, String... path) {
        ONode node = root;
        for (String key : path) {
            node = node.get(key);
        }
        return node;
    }

    static String build(Target t, List<ChatMessage> messages) {
        return t.dialect.buildRequestJson(t.config, ChatOptions.of(), messages, false).toJson();
    }

    @Test
    public void sameHistorySerializesIdentically() {
        for (Target t : targets()) {
            assertEquals(build(t, history()), build(t, history()), t.name);
        }
    }

    @Test
    public void appendingKeepsEarlierMessagesUnchanged() {
        for (Target t : targets()) {
            List<ChatMessage> base = history();
            ONode before = array(t.dialect.buildRequestJson(t.config, ChatOptions.of(), base, false), t.arrayPath);

            List<ChatMessage> grown = new ArrayList<>(history());
            grown.add(ChatMessage.ofUser("and tomorrow?"));
            grown.add(ChatMessage.ofAssistant("cloudy"));
            ONode after = array(t.dialect.buildRequestJson(t.config, ChatOptions.of(), grown, false), t.arrayPath);

            int n = before.getArray().size();
            for (int i = 0; i < n; i++) {
                assertEquals(before.get(i).toJson(), after.get(i).toJson(), t.name + " #" + i);
            }
        }
    }
}
