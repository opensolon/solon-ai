package features.ai.talents.text2sql;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.talents.text2sql.SchemaMode;
import org.noear.solon.ai.talents.text2sql.Text2SqlTalent;
import org.noear.solon.annotation.Inject;
import org.noear.solon.data.sql.SqlUtils;
import org.noear.solon.test.SolonTest;

/**
 * Text2SqlTalent 选项是否生效（不调用大模型）
 */
@SolonTest
public class Text2SqlTalentOptionsTest {
    @Inject("h2")
    SqlUtils sqlUtils;

    @BeforeEach
    public void init() throws Exception {
        sqlUtils.initDatabase("classpath:db.sql");
    }

    @Test
    public void schemaModeAutoByTableCount() {
        Text2SqlTalent talent = new Text2SqlTalent(sqlUtils, "users", "orders");
        talent.onAttach(null);

        //表不多：FULL，只暴露 execute_sql
        Assertions.assertEquals(1, talent.getTools(null).size());
        Assertions.assertTrue(talent.getInstruction(null).contains("数据库结构 (Schema)"));
    }

    @Test
    public void schemaModeManualIsKept() {
        Text2SqlTalent talent = new Text2SqlTalent(sqlUtils, "users", "orders")
                .schemaMode(SchemaMode.DYNAMIC);
        talent.onAttach(null);

        //手动指定的 DYNAMIC 不再被表数量覆盖
        Assertions.assertEquals(2, talent.getTools(null).size());
        Assertions.assertTrue(talent.getInstruction(null).contains("数据库目录与关系地图"));
    }

    @Test
    public void readOnlyInstructionAndWrite() {
        Text2SqlTalent readOnly = new Text2SqlTalent(sqlUtils, "users");
        readOnly.onAttach(null);
        Assertions.assertTrue(readOnly.getInstruction(null).contains("只读模式"));
        Assertions.assertTrue(readOnly.executeSql("UPDATE users SET name = name WHERE user_id = -1")
                .startsWith("Error: Restricted to SELECT only."));

        Text2SqlTalent writable = new Text2SqlTalent(sqlUtils, "users").readOnly(false);
        writable.onAttach(null);
        String ins = writable.getInstruction(null);
        Assertions.assertFalse(ins.contains("只读模式"), ins);
        Assertions.assertTrue(ins.contains("允许写操作"), ins);

        String result = writable.executeSql("UPDATE users SET name = name WHERE user_id = -1");
        Assertions.assertEquals("Update OK. 0 rows affected.", result);

        //查询照常
        Assertions.assertFalse(writable.executeSql("SELECT user_id FROM users").startsWith("Error"));
    }
}
