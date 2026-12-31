# SemanticTalent 业务语义（4.3 预览）

为什么 SQL 执行成功，销售额却算错了？同一批订单，只统计当前已付款的订单是 5300 元；若按下单月统计、计入已退款订单再减去退款明细，就是 5500 元。表结构无法决定用哪个口径。让 `SemanticTalent` 说明口径，让 `Text2SqlTalent` 查库。

只需额外引入下列模块。示例使用当前开发版（需先安装到本地），正式版请与项目的 Solon AI 版本对齐。若父级 BOM 尚未管理此模块，不能省略版本。

```xml
<dependency>
    <groupId>org.noear</groupId>
    <artifactId>solon-ai-talent-semantic</artifactId>
    <version>4.3.0-SNAPSHOT</version>
</dependency>
```

## 术语表

```java
import org.noear.solon.ai.talents.semantic.SemanticTalent;

SemanticTalent glossary = new SemanticTalent()
    .term("销售额", "只汇总 orders.status=1 的 total_amount，空集为 0 元")
    .term("统计月份", "按 orders.order_date 所在自然月计算");

// 在已有的 ChatModel.Builder 上挂载（sqlTalent 为已配置的只读 Text2SqlTalent）
String answer = builder.defaultTalentAdd(glossary).defaultTalentAdd(sqlTalent)
    .build().prompt("2026 年 1 月销售额是多少？").call().getContent();
```

## 用 Java Builder 定义可复用模型

```java
import org.noear.solon.ai.talents.semantic.SemanticModel;
import org.noear.solon.ai.talents.semantic.SemanticMode;
import org.noear.solon.ai.talents.semantic.SemanticTalent;

SemanticModel model = SemanticModel.builder().name("finance")
    .entity("Customer", e -> e.name("客户").metadata("sql.table", "users"))
    .entity("Order", e -> e.name("订单").metadata("sql.table", "orders")
        .property("date", p -> p.name("下单日").metadata("sql.column", "order_date"))
        .property("amount", p -> p.name("金额").unit("元").metadata("sql.column", "total_amount")))
    .relation("purchases", r -> r.source("Customer").target("Order")
        .name("购买").cardinality("1:N").description("users.user_id = orders.user_id"))
    .term("paid", t -> t.name("已付款").entity("Order").description("orders.status=1"))
    .metric("sales", m -> m.name("销售额").alias("成交额").entity("Order").term("paid")
        .formula("仅汇总已付款订单的金额，空集返回 0").timeField("Order.date").unit("元"))
    .action("cancel", a -> a.entity("Order").tool("cancel_order").precondition("订单未付款"))
    .build();
SemanticTalent semantic = new SemanticTalent(model).mode(SemanticMode.AUTO)
    .maxDepth(1).maxEntities(8).maxContextLength(6000);

// 在已有 ChatModel 或 Agent 的 builder 上，与现有 sqlTalent 组合：
// builder.defaultTalentAdd(semantic).defaultTalentAdd(sqlTalent);
```

模型构建时校验 ID、引用类型、时间属性和显式指标依赖环；`model.getWarnings()` 可查看歧义。首次挂载或读取指令、工具后不能修改配置。共享不可变模型前，应用应先按可见范围构建不同模型；不要将不可信文本、凭证或受限业务信息放入模型。属性、元数据及动作也可能出现在提示或工具结果中。

- `FULL`：全量渲染，不提供探索工具；超出预算时报错。
- `AUTO`：默认，全量超出预算后转入 `DYNAMIC`。
- `DYNAMIC`：本地按名称、ID、别名和属性匹配当前问题，补充依赖和关系邻居；不调用额外模型。`semantic_search(keyword)` 搜索候选（最多 20 条），`semantic_describe(id)` 按顶级 ID 获取定义。没有匹配不代表业务事实不存在。工具名固定，同一请求请合并领域到一个模型，避免同名工具冲突。
- 预算按 Java 字符串长度（默认 6000，至少 128）计算，仅限制本插件的指令或单次工具输出，并非整个请求的 Token 限额。动态指令按整条定义取舍；`semantic_describe` 遇到长定义会在末尾返回 `nextOffset`，用相同 ID 和该 `offset` 续读至结束。重要口径建议优先 FULL。
- 公式、映射和动作仅作描述，不自动执行或授权。实际操作必须在后端完成校验和审计。需要保证金额正确时应使用已验证的指标服务或固定查询。

## 财务评测

在仓库根目录运行定向离线测试（不要用 Semantic*Test，以免匹配其它模块的网络测试）：

```bash
mvn -o -pl :solon-ai-talents -am test -Dtest=SemanticModelTest,SemanticResolverTest,SemanticTalentTest,FinanceSemanticTest,FinanceLlmTest,Text2SqlTalentOptionsTest -Dsurefire.failIfNoSpecifiedTests=false -DskipTests=false -Dsemantic.live=false
```

[评测代码](../solon-ai-talents/solon-ai-talents/src/test/java/features/ai/talents/semantic) 在独立 H2 中生成 54 个问题、两种口径的参考结果，写入聚合模块 `target/semantic/reference.tsv`。2026 年 1 月，PAID 为 5300 元，NET 为 5500 元。按下单月归属，退款先按订单汇总。这是参考 SQL 结果，不是模型得分。

需要支持工具调用的模型。通过环境设置 `SEMANTIC_API_URL`、`SEMANTIC_API_KEY`、`SEMANTIC_MODEL` 后显式启用；请求会发送测试库结构和查询结果，可能产生费用：

```bash
mvn -pl :solon-ai-talents -am test -Dtest=FinanceLlmTest -Dsurefire.failIfNoSpecifiedTests=false -DskipTests=false -Dsemantic.live=true -Dsemantic.questions=2
```

每个口径每组 2 题，共 12 次问答。去掉 questions 参数为 324 次问答，工具调用可能触发多次模型请求。A 无额外定义，B 同口径普通文本，C 结构化 FULL。`target/semantic/live-*.tsv` 记录答案、精确数值对比、耗时及响应报告的 Token（缺失记 -1）。请固定模型及服务配置、多轮复跑；该评测不覆盖动态召回或 SQL 路径审计，不能据此断言动态模式节省 Token。
