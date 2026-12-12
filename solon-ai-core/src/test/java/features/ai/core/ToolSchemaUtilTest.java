package features.ai.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.module.jsonSchema.JsonSchema;
import com.fasterxml.jackson.module.jsonSchema.JsonSchemaGenerator;
import org.junit.jupiter.api.Test;
import org.noear.snack4.ONode;
import org.noear.snack4.jsonschema.SchemaKeyword;
import org.noear.snack4.jsonschema.validate.JsonSchemaValidator;
import org.noear.solon.ai.annotation.ToolMapping;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.MethodToolProvider;
import org.noear.solon.ai.chat.tool.ToolSchemaUtil;
import org.noear.solon.annotation.Body;
import org.noear.solon.annotation.Param;
import reactor.core.publisher.Mono;

import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @author noear 2025/4/29 created
 */
public class ToolSchemaUtilTest {
    @Test
    public void type_case1() {
        ONode schemaNode = ToolSchemaUtil.createSchema(BigDecimal.class)
                .set(SchemaKeyword.DESCRIPTION, "test");

        System.out.println(schemaNode);
        assert "{\"type\":\"number\",\"description\":\"test\"}"
                .equals(schemaNode.toJson());
    }

    @Test
    public void type_case2() {
        ONode schemaNode = ToolSchemaUtil.createSchema(String[].class)
                .set(SchemaKeyword.DESCRIPTION, "test");

        System.out.println(schemaNode);
        assert "{\"type\":\"array\",\"items\":{\"type\":\"string\"},\"description\":\"test\"}"
                .equals(schemaNode.toJson());
    }


    @Test
    public void objectArrayFiltersAllowMixedValues() throws Throwable {
        FunctionTool tool = new MethodToolProvider(new SearchTool()).getTools().iterator().next();
        ONode fields = ONode.ofJson(tool.inputSchema()).get("properties");
        ONode filters = fields.get("filters").get("additionalProperties");
        assertEquals("array", filters.get("type").getString());
        assertEquals("{}", filters.get("items").toJson());
        assertEquals("string", fields.get("ids").get("items").get("type").getString());

        ONode values = ONode.ofJson("[\"approved\",1788796800000,null]");
        new JsonSchemaValidator(filters).validate(values);
        assertEquals(values.toJson(), tool.handle(Collections.singletonMap("filters",
                Collections.singletonMap("values", values.toBean(List.class)))));
    }

    public static class SearchTool {
        @ToolMapping(description = "查询")
        public String search(@Body SearchArgs args) {
            return ONode.serialize(args.filters.get("values"));
        }
    }

    public static class SearchArgs {
        @Param(required = false)
        public Map<String, Object[]> filters;
        public String[] ids;
    }

    @Test
    public void entity_case1() {
        ONode schemaNode = ToolSchemaUtil.createSchema(User.class)
                .set(SchemaKeyword.DESCRIPTION, "test");

        System.out.println(schemaNode);
        assert "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"integer\",\"description\":\"用户Id\"},\"name\":{\"type\":\"string\",\"description\":\"用户名\"}},\"required\":[\"id\",\"name\"],\"description\":\"test\"}"
                .equals(schemaNode.toJson());
    }

    @Test
    public void entity_case2() {
        ONode schemaNode = ToolSchemaUtil.createSchema(User[].class)
                .set(SchemaKeyword.DESCRIPTION, "test");

        System.out.println(schemaNode);
        assert "{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"integer\",\"description\":\"用户Id\"},\"name\":{\"type\":\"string\",\"description\":\"用户名\"}},\"required\":[\"id\",\"name\"]},\"description\":\"test\"}"
                .equals(schemaNode.toJson());
    }

    @Test
    public void entity_case3() {
        CaseTool caseTool = new CaseTool();
        MethodToolProvider provider = new MethodToolProvider(caseTool);
        FunctionTool functionTool = new ArrayList<>(provider.getTools()).get(0);

        System.out.println(functionTool.inputSchema());

        assert "{\"type\":\"object\",\"properties\":{\"caseBo\":{\"type\":\"object\",\"properties\":{\"aDouble1\":{\"type\":\"number\",\"description\":\"aDouble1\"},\"aFloat1\":{\"type\":\"number\",\"description\":\"aFloat1\"},\"alist1\":{\"type\":\"array\",\"items\":{\"type\":\"string\"},\"description\":\"alist1\"},\"caseId\":{\"type\":\"integer\",\"description\":\"案件ID, 传递时使用String类型\"},\"caseVal\":{\"type\":\"number\",\"description\":\"案值（万元）\"},\"caseVal2\":{\"type\":\"integer\",\"description\":\"案值2（万元）\"},\"comMeaDuration\":{\"type\":\"integer\",\"description\":\"行政强制措施期限\"},\"defensePerson\":{\"type\":\"string\",\"description\":\"陈述申辩人\"},\"defenseRecorder\":{\"type\":\"string\",\"description\":\"陈述申辩记录人\"},\"discretionSummary\":{\"type\":\"string\",\"description\":\"自由裁量情况总结\"},\"ext\":{\"type\":\"object\",\"additionalProperties\":true,\"description\":\"案件的拓展数据\"},\"needDefense\":{\"type\":\"boolean\",\"description\":\"是否陈述申辩\"},\"penaltyNoticeTime\":{\"type\":\"string\",\"format\":\"date-time\",\"description\":\"行政处罚告知时间\"}},\"required\":[\"caseId\",\"comMeaDuration\",\"aFloat1\",\"aDouble1\",\"discretionSummary\",\"ext\",\"alist1\",\"penaltyNoticeTime\",\"needDefense\",\"defenseRecorder\",\"defensePerson\",\"caseVal\",\"caseVal2\"],\"description\":\"查询条件\"},\"pageNum\":{\"type\":\"integer\",\"description\":\"页码\"},\"pageSize\":{\"type\":\"integer\",\"description\":\"每页条数\"}},\"required\":[\"caseBo\",\"pageNum\",\"pageSize\"]}"
                .equals(functionTool.inputSchema());
    }

    @Test
    public void entity_case4() throws JsonProcessingException {
        ObjectMapper mapper = new ObjectMapper();

        JsonSchemaGenerator generator = new JsonSchemaGenerator(mapper);
        JsonSchema schema = generator.generateSchema(CaseBo.class);
        JsonNode jsonNode = mapper.valueToTree(schema);
        System.out.println(jsonNode.toPrettyString());
    }

    @Test
    public void ignoreOutputSchemaTest() throws Exception {
        assert ToolSchemaUtil.isIgnoreOutputSchema(String.class);
        assert ToolSchemaUtil.isIgnoreOutputSchema(Integer.class);
        assert ToolSchemaUtil.isIgnoreOutputSchema(int.class);
        assert ToolSchemaUtil.isIgnoreOutputSchema(Date.class);
        assert ToolSchemaUtil.isIgnoreOutputSchema(Boolean.class);
        assert ToolSchemaUtil.isIgnoreOutputSchema(boolean.class);
        assert ToolSchemaUtil.isIgnoreOutputSchema(BigDecimal.class);


        Type t1 = this.getClass().getMethod("m1").getGenericReturnType();
        Type t2 = this.getClass().getMethod("m2").getGenericReturnType();

        assert ToolSchemaUtil.isIgnoreOutputSchema(t1);
        assert ToolSchemaUtil.isIgnoreOutputSchema(t2);
    }

    public static Mono<String> m1() {
        return null;
    }

    public static CompletableFuture<String> m2() {
        return null;
    }

    public static class User {
        @Param(description = "用户Id")
        public int id;
        @Param(description = "用户名")
        public String name;
    }
}