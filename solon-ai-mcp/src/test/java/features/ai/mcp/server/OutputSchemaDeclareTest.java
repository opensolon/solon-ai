package features.ai.mcp.server;

import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.annotation.ToolMapping;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.MethodToolProvider;
import org.noear.solon.ai.mcp.server.McpServerProperties;
import org.noear.solon.ai.mcp.server.manager.McpResultResponder;
import org.noear.solon.ai.mcp.server.manager.ModernToolRegistry;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 规范要求 outputSchema 根类型为 object：只有这类工具才声明输出架构、返回 structuredContent
 */
public class OutputSchemaDeclareTest {
    public static class UserInfo {
        public String name = "noear";
        public int age = 18;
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

        Assertions.assertEquals(tools.get("pojoValue").outputSchema(),
                McpResultResponder.outputSchemaOf(props, tools.get("pojoValue")));
        Assertions.assertEquals(tools.get("mapValue").outputSchema(),
                McpResultResponder.outputSchemaOf(props, tools.get("mapValue")));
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
    }
}
