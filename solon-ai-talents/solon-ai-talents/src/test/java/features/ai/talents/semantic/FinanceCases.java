package features.ai.talents.semantic;

import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.noear.solon.ai.talents.semantic.SemanticMode;
import org.noear.solon.ai.talents.semantic.SemanticModel;
import org.noear.solon.ai.talents.semantic.SemanticTalent;
import org.noear.solon.ai.talents.text2sql.Text2SqlTalent;

import java.io.InputStreamReader;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class FinanceCases implements AutoCloseable {
    enum Policy {
        PAID("只计 status=1 的订单，不计未付款及已退款订单。", "SUM(total_amount)",
                "o.total_amount", "o.status=1"),
        NET("计 status IN (1,2)，按 order_id 先汇总 order_refunds.refund_amount，再左联订单，每单只扣一次，无退款扣零。",
                "SUM(total_amount - COALESCE(每单退款合计,0))",
                "o.total_amount - COALESCE((SELECT SUM(r.refund_amount) FROM order_refunds r WHERE r.order_id=o.order_id),0)",
                "o.status IN (1,2)");

        final String rule, formula, amount, filter;

        Policy(String rule, String formula, String amount, String filter) {
            this.rule = "按 order_date 归属，空集返回0。" + rule;
            this.formula = formula;
            this.amount = amount;
            this.filter = filter;
        }

        String plain() {
            return "财务：订单表 orders 的金额字段是 total_amount。销售额（元）：" + rule + "计算式：" + formula;
        }

        SemanticTalent semantic() {
            SemanticModel model = SemanticModel.builder().name("财务")
                    .entity("Order", e -> e.name("订单").metadata("table", "orders")
                            .property("amount", p -> p.name("金额 total_amount")))
                    .term("sales", t -> t.name("销售额").entity("Order").description(rule))
                    .metric("salesAmount", m -> m.name("销售额").entity("Order").term("sales").formula(formula).unit("元"))
                    .build();
            return new SemanticTalent(model).mode(SemanticMode.FULL);
        }
    }

    static final class Item {
        final Policy policy;
        final String question, sql;
        final BigDecimal expected;

        Item(Policy policy, String question, String sql, BigDecimal expected) {
            this.policy = policy;
            this.question = question;
            this.sql = sql;
            this.expected = expected;
        }
    }

    private final Connection db;
    private final JdbcDataSource reader = new JdbcDataSource();

    FinanceCases() throws Exception {
        reader.setURL("jdbc:h2:mem:finance_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        reader.setUser("sa");
        db = reader.getConnection();
        try (Statement s = db.createStatement()) {
            for (String file : new String[]{"/db.sql", "/semantic/edges.sql"}) {
                try (Reader in = new InputStreamReader(getClass().getResourceAsStream(file), StandardCharsets.UTF_8)) {
                    RunScript.execute(db, in);
                }
            }
            s.execute("CREATE USER analyst PASSWORD ''");
            s.execute("GRANT SELECT ON users, orders, order_refunds TO analyst");
            reader.setUser("analyst");
        } catch (Exception e) {
            db.close();
            throw e;
        }
    }

    Text2SqlTalent database() {
        return new Text2SqlTalent(reader, "users", "orders", "order_refunds").readOnly(true);
    }

    List<Item> items() throws Exception {
        List<Item> result = new ArrayList<>();
        String[][] periods = {
                {"2026年1月", "2026-01-01", "2026-02-01"}, {"2026年2月", "2026-02-01", "2026-03-01"},
                {"2026年3月", "2026-03-01", "2026-04-01"}, {"2026年4月", "2026-04-01", "2026-05-01"},
                {"2026年一季度", "2026-01-01", "2026-04-01"}, {"2026年前四个月", "2026-01-01", "2026-05-01"},
                {"2025年12月至2026年1月", "2025-12-01", "2026-02-01"},
                {"2026年2月上旬", "2026-02-01", "2026-02-11"}, {"2026年3月至4月", "2026-03-01", "2026-05-01"}
        };
        String[][] groups = {{"", "1=1"}, {"VIP用户", "u.is_vip=1"}, {"普通用户", "u.is_vip=0"},
                {"张三", "u.user_id=1"}, {"李四", "u.user_id=2"}, {"王五", "u.user_id=3"}};
        try (Statement s = db.createStatement()) {
            for (String[] period : periods) {
                for (String[] group : groups) {
                    String question = period[0] + group[0] + "的销售额是多少元？";
                    for (Policy policy : Policy.values()) {
                        String sql = "SELECT COALESCE(SUM(" + policy.amount + "),0) AS sales FROM orders o "
                                + "JOIN users u ON u.user_id=o.user_id WHERE " + policy.filter + " AND " + group[1]
                                + " AND o.order_date >= DATE '" + period[1] + "' AND o.order_date < DATE '" + period[2] + "'";
                        try (ResultSet rows = s.executeQuery(sql)) {
                            rows.next();
                            result.add(new Item(policy, question, sql, rows.getBigDecimal(1)));
                        }
                    }
                }
            }
        }
        return result;
    }

    @Override
    public void close() throws Exception {
        db.close();
    }
}
