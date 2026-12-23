package features.ai.mcp.server;

import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessAsyncServer;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import io.modelcontextprotocol.spec.McpStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.noear.snack4.ONode;
import org.noear.snack4.jsonschema.JsonSchema;
import org.noear.solon.ai.annotation.ToolMapping;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.MethodToolProvider;
import org.noear.solon.ai.mcp.server.McpServerProperties;
import org.noear.solon.ai.mcp.server.manager.McpResultResponder;
import org.noear.solon.ai.mcp.server.manager.ModernToolRegistry;
import org.noear.solon.ai.mcp.server.manager.StatefulToolRegistry;
import org.noear.solon.ai.mcp.server.manager.StatelessToolRegistry;

import java.util.Arrays;
import java.util.Date;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.lang.reflect.Proxy;
import reactor.core.publisher.Mono;

/**
 * MCP 规范要求 outputSchema 根类型为 object：只有这类工具才声明输出架构、返回 structuredContent
 */
public class OutputSchemaDeclareTest {
    public static class UserInfo {
        public String name = "noear";
        public int age = 18;
    }

    public static class NullableInfo {
        @org.noear.solon.annotation.Param(description = "可空名称")
        public String name;
        public UserInfo nested = new UserInfo();
    }

    public static class DateInfo {
        public Date created = new Date(1788796800000L);
    }

    public static class Tools {
        @ToolMapping(description = "返回 Object")
        public Object anyValue() {
            return "ok";
        }

        @ToolMapping(description = "返回 List")
        public List<String> listValue() {
            return Arrays.asList("a", "b");
        }

        @ToolMapping(description = "返回数组")
        public String[] arrayValue() {
            return new String[]{"a", "b"};
        }

        @ToolMapping(description = "返回 POJO")
        public UserInfo pojoValue() {
            return new UserInfo();
        }

        @ToolMapping(description = "返回 Map")
        public Map<String, Object> mapValue() {
            return Collections.singletonMap("env", "prod");
        }

        @ToolMapping(description = "返回协议结果")
        public CallToolResult protocolResult() {
            return CallToolResult.builder().addTextContent("raw").isError(false).build();
        }

        @ToolMapping(description = "返回可空字段")
        public NullableInfo nullableInfo() {
            return new NullableInfo();
        }

        @ToolMapping(description = "返回日期")
        public DateInfo dateInfo() {
            return new DateInfo();
        }
    }

    private static Map<String, FunctionTool> tools() {
        Map<String, FunctionTool> map = new HashMap<>();
        for (FunctionTool tool : new MethodToolProvider(new Tools()).getTools()) {
            map.put(tool.name(), tool);
        }
        return map;
    }

    private static McpServerProperties props(boolean enableOutputSchema) {
        McpServerProperties props = new McpServerProperties();
        props.setEnableOutputSchema(enableOutputSchema);
        return props;
    }

    @Test
    public void outputSchemaOf_onlyObjectRoot() {
        Map<String, FunctionTool> tools = tools();
        McpServerProperties props = props(true);

        Assertions.assertNull(McpResultResponder.outputSchemaOf(props, tools.get("anyValue")));
        Assertions.assertNull(McpResultResponder.outputSchemaOf(props, tools.get("listValue")));
        Assertions.assertNull(McpResultResponder.outputSchemaOf(props, tools.get("arrayValue")));
        Assertions.assertNull(McpResultResponder.outputSchemaOf(props, tools.get("protocolResult")));

        String pojoSchema = McpResultResponder.outputSchemaOf(props, tools.get("pojoValue"));
        Assertions.assertEquals("object", ONode.ofJson(pojoSchema).get("type").getString());
        Assertions.assertEquals("object", ONode.ofJson(McpResultResponder.outputSchemaOf(props, tools.get("mapValue")))
                .get("type").getString());
        Assertions.assertNull(ONode.ofJson(pojoSchema).getOrNull("required"));
    }

    @Test
    public void outputSchemaOf_disabled() {
        McpServerProperties props = props(false);

        for (FunctionTool tool : tools().values()) {
            Assertions.assertNull(McpResultResponder.outputSchemaOf(props, tool), tool.name());
        }
    }

    @Test
    public void toolResult_structuredContentOnlyForObjectRoot() {
        Map<String, FunctionTool> tools = tools();
        McpServerProperties props = props(true);

        CallToolResult anyRst = McpResultResponder.buildToolResult(props, tools.get("anyValue"), "ok", null).block();
        Assertions.assertNull(anyRst.structuredContent());
        Assertions.assertFalse(anyRst.isError());

        CallToolResult listRst = McpResultResponder.buildToolResult(props, tools.get("listValue"), Arrays.asList("a", "b"), null).block();
        Assertions.assertNull(listRst.structuredContent());
        Assertions.assertFalse(listRst.isError());

        CallToolResult pojoRst = McpResultResponder.buildToolResult(props, tools.get("pojoValue"), new UserInfo(), null).block();
        Assertions.assertNotNull(pojoRst.structuredContent());
        Assertions.assertEquals("noear", ((Map<?, ?>) pojoRst.structuredContent()).get("name"));
        JsonSchema.DEFAULT.validate(ONode.ofJson(McpResultResponder.outputSchemaOf(props, tools.get("pojoValue"))),
                ONode.ofBean(pojoRst.structuredContent()));

        CallToolResult nullRst = McpResultResponder.buildToolResult(props, tools.get("pojoValue"), null, null).block();
        Assertions.assertTrue(nullRst.isError());
        Assertions.assertTrue(((TextContent) nullRst.content().get(0)).text().contains("returned null"));

        CallToolResult nullableRst = McpResultResponder.buildToolResult(props, tools.get("nullableInfo"), new NullableInfo(), null).block();
        Assertions.assertFalse(nullableRst.isError());
        Assertions.assertFalse(((Map<?, ?>) nullableRst.structuredContent()).containsKey("name"));
        JsonSchema.DEFAULT.validate(ONode.ofJson(McpResultResponder.outputSchemaOf(props, tools.get("nullableInfo"))),
                ONode.ofBean(nullableRst.structuredContent()));

        CallToolResult dateRst = McpResultResponder.buildToolResult(props, tools.get("dateInfo"), new DateInfo(), null).block();
        Object date = ((Map<?, ?>) dateRst.structuredContent()).get("created");
        Assertions.assertEquals("2026-09-07T16:00:00Z", date);
        JsonSchema.DEFAULT.validate(ONode.ofJson(McpResultResponder.outputSchemaOf(props, tools.get("dateInfo"))),
                ONode.ofBean(dateRst.structuredContent()));
    }

    @Test
    public void statefulRegistry_declaresOnlyObjectRoot() {
        McpAsyncServer server = McpServer.async(transport(McpServerTransportProvider.class))
                .capabilities(io.modelcontextprotocol.spec.McpSchema.ServerCapabilities.builder().tools(true).build())
                .build();
        try {
            StatefulToolRegistry registry = new StatefulToolRegistry(() -> server, null);
            addLegacyTools(registry);
            assertLegacyDefinitions(server.listTools().collectList().block());
        } finally {
            server.close();
        }
    }

    @Test
    public void statelessRegistry_declaresOnlyObjectRoot() {
        McpStatelessAsyncServer server = McpServer.async(transport(McpStatelessServerTransport.class))
                .capabilities(io.modelcontextprotocol.spec.McpSchema.ServerCapabilities.builder().tools(true).build())
                .build();
        try {
            StatelessToolRegistry registry = new StatelessToolRegistry(() -> server, null);
            addLegacyTools(registry);
            assertLegacyDefinitions(server.listTools().collectList().block());
        } finally {
            server.close();
        }
    }

    private static <T> T transport(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (method.getName().equals("protocolVersions")) {
                return Arrays.asList("2025-03-26", "2025-06-18", "2025-11-25");
            }
            if (method.getReturnType() == Mono.class) {
                return Mono.empty();
            }
            return null;
        }));
    }

    private static void addLegacyTools(Object registry) {
        McpServerProperties props = props(true);
        for (FunctionTool tool : tools().values()) {
            if (registry instanceof StatefulToolRegistry) {
                ((StatefulToolRegistry) registry).add(props, tool);
            } else {
                ((StatelessToolRegistry) registry).add(props, tool);
            }
        }
    }

    private static void assertLegacyDefinitions(List<io.modelcontextprotocol.spec.McpSchema.Tool> defs) {
        Map<String, io.modelcontextprotocol.spec.McpSchema.Tool> byName = new HashMap<>();
        for (io.modelcontextprotocol.spec.McpSchema.Tool tool : defs) {
            byName.put(tool.name(), tool);
        }
        Assertions.assertNull(byName.get("anyValue").outputSchema());
        Assertions.assertNull(byName.get("listValue").outputSchema());
        Assertions.assertNull(byName.get("arrayValue").outputSchema());
        Assertions.assertNull(byName.get("protocolResult").outputSchema());
        Assertions.assertEquals("object", byName.get("pojoValue").outputSchema().get("type"));
        Assertions.assertEquals("object", byName.get("mapValue").outputSchema().get("type"));
    }

    @Test
    public void modernRegistry_declaresOnlyObjectRoot() {
        ModernToolRegistry registry = new ModernToolRegistry(null);
        McpServerProperties props = props(true);
        for (FunctionTool tool : tools().values()) {
            registry.add(props, tool);
        }

        Map<String, McpSchema.Tool> defs = new HashMap<>();
        for (McpSchema.Tool def : registry.list(null, null).block().tools()) {
            defs.put(def.name(), def);
        }

        Assertions.assertNull(defs.get("anyValue").outputSchema());
        Assertions.assertNull(defs.get("listValue").outputSchema());
        Assertions.assertNull(defs.get("arrayValue").outputSchema());
        Assertions.assertEquals("object", defs.get("pojoValue").outputSchema().get("type"));
        Assertions.assertEquals("object", defs.get("mapValue").outputSchema().get("type"));
        Assertions.assertNull(defs.get("protocolResult").outputSchema());

        CallToolResult raw = McpResultResponder.buildToolResult(props, tools().get("protocolResult"),
                CallToolResult.builder().addTextContent("raw").isError(false).build(), null).block();
        Assertions.assertFalse(raw.isError());
        Assertions.assertNull(raw.structuredContent());
    }
}
