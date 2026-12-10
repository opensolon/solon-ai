package features.ai.harness;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.noear.solon.ai.agent.session.InMemoryAgentSession;
import org.noear.solon.ai.harness.HarnessEngine;
import org.noear.solon.ai.harness.agent.AgentDefinition;
import org.noear.solon.ai.harness.agent.AgentManager;
import org.noear.solon.ai.harness.agent.BuiltinAgentI18n;
import org.noear.solon.ai.harness.permission.PermissionBehavior;
import org.noear.solon.ai.util.Markdown;
import org.noear.solon.ai.util.MarkdownUtil;
import org.noear.solon.core.util.Assert;
import org.noear.solon.test.SolonTest;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 *
 * @author noear 2026/3/20 created
 *
 */
@SolonTest
public class AgentDefaultTest {
    @Test
    public void case1() {
        HarnessEngine engine = HarnessEngine.of(".", ".").sessionProvider((id, parentId, c) -> InMemoryAgentSession.of(id)).build();
        AgentManager agentManager = engine.getAgentManager();

        AgentDefinition bash = agentManager.getAgent("bash");
        AgentDefinition explore = agentManager.getAgent("explore");
        AgentDefinition general_purpose = agentManager.getAgent("general");
        AgentDefinition plan = agentManager.getAgent("plan");

        Assertions.assertNotNull(bash);
        Assertions.assertNotNull(explore);
        Assertions.assertNotNull(general_purpose);
        Assertions.assertNotNull(plan);

        assert bash.getMetadata().getTools().contains("bash");
        assert bash.getMetadata().getTools().contains("list");
        //bash 没有专用文件编辑工具（写文件只能经由 shell）
        Assertions.assertFalse(bash.getMetadata().getTools().contains("edit"));
        Assertions.assertFalse(bash.getMetadata().getTools().contains("write"));

        assert explore.getMetadata().getTools().contains("list");

        assert general_purpose.getMetadata().getTools().contains("*");
        //general 没有正文：走 ReAct 默认提示词，不被整段替换掉核心规则
        Assertions.assertTrue(Assert.isEmpty(general_purpose.getSystemPrompt()));
        //"*" 只展开公有工具，mcp 需显式声明；memory 不再给子代理（参照 ZCode：只在主会话启用，要用须显式声明）
        assert general_purpose.getMetadata().getTools().contains("mcp");
        assert general_purpose.getMetadata().getTools().contains("memory") == false;
        //子代理不嵌套委派
        Assertions.assertTrue(general_purpose.getMetadata().getDisallowedTools().contains("task"));
        Assertions.assertFalse(general_purpose.getMetadata().getDisallowedTools().contains("generate"), "generate 已移除，不再需要禁用");

        assert plan.getMetadata().getTools().contains("webfetch");
        //plan 声明 todo 后，子代理走内存版计划（AgentFactory#todoToolAddDo）
        assert plan.getMetadata().getTools().contains("todo");
        Assertions.assertFalse(plan.getMetadata().getTools().contains("edit"));

        //4.3.0 去掉 LSP：内置定义不再声明 lsp，提示词也不再提代码导航
        for (AgentDefinition def : Arrays.asList(explore, plan, general_purpose, bash)) {
            Assertions.assertFalse(def.getMetadata().getTools().contains("lsp"), def.getMetadata().getName());
            Assertions.assertFalse(String.valueOf(def.getSystemPrompt()).contains("LSP"), def.getMetadata().getName());
        }

        //explore / plan 可执行只读命令（查 git 历史等）：只读由 permissionRules 兜底（子代理执行前判定，见 AgentPermissionGuardTest），提示词同步说明
        for (AgentDefinition readOnly : Arrays.asList(explore, plan)) {
            String name = readOnly.getMetadata().getName();
            Assertions.assertTrue(readOnly.getMetadata().getTools().contains("bash"), name);
            Assertions.assertTrue(readOnly.getMetadata().hasPermissionRules(), name);
            Assertions.assertTrue(readOnly.getMetadata().getPermissionRules().stream().anyMatch(r ->
                    "bash".equals(r.toolName()) && r.behavior() == PermissionBehavior.DENY && !r.pattern().isPresent() && r.priority() < 0),
                    name + " 的 shell 兜底拒绝");
            Assertions.assertTrue(readOnly.getSystemPrompt().contains("shell 受权限规则约束"), name);
        }
        //两份定义各写一遍同一白名单（没有共享规则的机制）：改一边必须同步改另一边
        Assertions.assertEquals(explore.getMetadata().getPermissionRules(), plan.getMetadata().getPermissionRules(),
                "explore 与 plan 的 shell 白名单应一致");

        //explore / plan 的描述写着「只读」，不能有文件编辑工具
        for (AgentDefinition readOnly : Arrays.asList(explore, plan)) {
            for (String tool : Arrays.asList("edit", "write", "*", "**")) {
                Assertions.assertFalse(readOnly.getMetadata().getTools().contains(tool),
                        readOnly.getMetadata().getName() + " 不应声明 " + tool);
            }
        }
    }

    /**
     * 语言版本只替换描述与正文（BuiltinAgentI18n）：工具等元数据写在语言文件里不会生效，
     * 只会在基础文件改动后悄悄过时，所以不许出现。
     */
    @Test
    public void i18nVariantsOnlyCarryNameAndDescription() throws Exception {
        for (String name : Arrays.asList("bash", "explore", "general", "plan", "git-summary")) {
            String path = BuiltinAgentI18n.I18N_PATH + name + "_en.md";
            List<String> lines;
            try (InputStream in = getClass().getClassLoader().getResourceAsStream(path)) {
                Assertions.assertNotNull(in, path);
                lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines().collect(Collectors.toList());
            }

            Markdown variant = MarkdownUtil.resolve(lines);
            Assertions.assertEquals(name, variant.getName(), path);
            Assertions.assertTrue(Assert.isNotEmpty(variant.getDescription()), path);
            for (String key : Arrays.asList("tools", "disallowedTools", "hidden", "model", "permissionRules")) {
                Assertions.assertFalse(variant.hasMeta(key), path + " 不应声明 " + key);
            }
        }
    }
}
