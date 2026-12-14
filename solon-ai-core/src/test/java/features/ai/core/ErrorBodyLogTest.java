/*
 * Copyright 2017-2026 noear.org and authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package features.ai.core;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.noear.snack4.ONode;
import org.noear.solon.ai.chat.ChatConfig;
import org.noear.solon.ai.chat.dialect.AbstractChatDialect;
import org.noear.solon.ai.chat.message.AssistantMessage;
import org.noear.solon.ai.chat.message.ChatMessage;

/**
 * 400 失败响应体日志相关的回归测试。
 *
 * <p>{@code HttpResponseException} 的消息只带状态行，不把 body 记进日志就等于丢失唯一证据
 * （如网关回的 invalid JSON request body）。同时锁定「有 tool_calls 时出站必须带 content 键」，
 * 该断言必须判序列化产物：snack4 在 toJson() 时会丢掉 null 键，只查 ONode.hasKey 会漏。
 *
 * @since 4.3.0
 */
public class ErrorBodyLogTest {
    /**
     * 有 tool_calls、无文本时，出站 JSON 必须带 content 键（值可为 null）。
     *
     * <p>这是 OpenAPI 兼容服务的硬要求；只断言 hasKey 会漏，因为 snack4 序列化会丢掉 null 键。
     */
    @Test
    public void assistantWithToolCallsShouldKeepContentKeyInJson() {
        ONode legacy = new ONode().set("role", "assistant").set("text", "");
        legacy.getOrNew("toolCallsRaw").asArray().addNew()
                .set("id", "call_1")
                .set("type", "function")
                .getOrNew("function")
                .set("name", "bash")
                .set("arguments", "{}");
        AssistantMessage msg = (AssistantMessage) ChatMessage.fromJson(legacy.toJson());

        //走真实出站路径（root 序列化）：方言把 Write_Nulls 设在根上，子节点单独 toJson 看不出效果
        ONode root = new TestDialect().buildRequestJson(
                new ChatConfig(),
                new org.noear.solon.ai.chat.ChatOptions(),
                java.util.Collections.singletonList(msg),
                true);
        String json = root.toJson();

        Assertions.assertTrue(json.contains("\"tool_calls\""), "tool_calls missing: " + json);
        Assertions.assertTrue(json.contains("\"content\""),
                "serialized JSON lost content key (snack4 drops null keys): " + json);
    }

    static class TestDialect extends AbstractChatDialect {
        @Override
        public boolean matched(ChatConfig config) {
            return true;
        }

        @Override
        public void parseResponseJson(org.noear.solon.ai.chat.event.ChatStreamContext ctx, String data) {
            //测试方言不解析响应
        }
    }
}
