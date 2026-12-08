package org.noear.solon.ai.harness.extension.memory;

import org.junit.jupiter.api.Test;
import org.noear.solon.ai.chat.message.ChatMessage;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.i18n.AiI18n;
import org.noear.solon.ai.i18n.testkit.GoldenFiles;
import org.noear.solon.ai.mount.source.InMemoryMountSource;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 记忆扩展对模型与用户可见文本的渲染快照（描述、指令、索引块、更新通知、提取提示词、/memory 命令）
 *
 * <p>清单里的修改时间统一替换为 {@code <time>}。</p>
 */
public class MemoryRenderGoldenTest {

    @Test
    public void testZh() throws Exception {
        GoldenFiles.verify(renderOf(null, "_zh"));
    }

    /**
     * 请求语言为中文时与默认一致
     */
    @Test
    public void testZhExplicit() throws Exception {
        GoldenFiles.verify(renderOf("zh-CN", "_zh"));
    }

    @Test
    public void testEn() throws Exception {
        GoldenFiles.verify(renderOf("en", "_en"));
    }

    static String norm(String text) {
        return text == null ? null : text.replaceAll("\\d{4}-\\d{2}-\\d{2}T[0-9:.]+Z", "<time>");
    }

    static Prompt prompt(String tag) {
        Prompt prompt = Prompt.of("hi");
        if (tag != null) {
            prompt.locale(AiI18n.toLocale(tag));
        }
        return prompt;
    }

    static InMemoryMountSource workspace() throws Exception {
        InMemoryMountSource s = new InMemoryMountSource();
        s.writeString("MEMORY.md", "<!-- 索引，每行一条 -->\n- [JDK 8](jdk8.md) — 本项目只能用 Java 8 语法\n");
        s.writeString("jdk8.md", "---\nname: jdk8\ndescription: 本项目只能用 Java 8 语法\nmetadata:\n  type: project\n---\n不要用 var、record。\n");
        return s;
    }

    static InMemoryMountSource user() throws Exception {
        InMemoryMountSource s = new InMemoryMountSource();
        s.writeString("MEMORY.md", "- [回答简短](terse.md) — 回答要简短，不要结尾总结\n");
        s.writeString("terse.md", "---\nname: terse\ndescription: 回答要简短\nmetadata:\n  type: feedback\n---\n不要结尾总结。\n");
        return s;
    }

    static Map<String, String> renderOf(String tag, String suffix) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        Locale locale = tag == null ? AiI18n.getDefaultLocale() : AiI18n.toLocale(tag);

        MemoryTalent both = new MemoryTalent(workspace(), user());
        MemoryTalent onlyWorkspace = new MemoryTalent(workspace(), null);
        MemoryTalent onlyUser = new MemoryTalent(null, user());

        if (tag == null) {
            out.put("memory_description" + suffix, both.description(null));
        }

        // ---- 指令（规则 + 索引）----
        out.put("memory_instruction_both" + suffix, both.getInstruction(prompt(tag)));
        out.put("memory_instruction_workspace" + suffix, onlyWorkspace.getInstruction(prompt(tag)));
        out.put("memory_instruction_user" + suffix, onlyUser.getInstruction(prompt(tag)));

        // ---- 索引截断与更新通知 ----
        InMemoryMountSource big = new InMemoryMountSource();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 5; i++) {
            sb.append("- [m").append(i).append("](m").append(i).append(".md) — 条目 ").append(i).append('\n');
            big.writeString("m" + i + ".md", "m" + i);
        }
        big.writeString("MEMORY.md", sb.toString());
        MemoryTalent truncated = new MemoryTalent(big, null);
        truncated.getStore().indexLimit(MemoryScope.WORKSPACE, 3, 25_000);
        out.put("memory_index_truncated" + suffix, truncated.renderIndexBlock(truncated.getStore().loadIndex(MemoryScope.WORKSPACE), locale));
        out.put("memory_index_update" + suffix, both.renderIndexUpdate(both.getStore().loadIndex(MemoryScope.WORKSPACE), locale));

        // ---- 对账：漏写索引的文件（超过 20 个只列 20 个）、索引指向的已删文件 ----
        InMemoryMountSource drift = new InMemoryMountSource();
        drift.writeString("MEMORY.md", "- [a](a.md) — A\n- [gone](gone.md) — 已删\n");
        drift.writeString("a.md", "A");
        for (int i = 0; i < 22; i++) {
            drift.writeString(String.format("o%02d.md", i), "---\nname: o" + i + "\ndescription: 漏写索引 " + i + "\n---\nx\n");
        }
        MemoryTalent drifted = new MemoryTalent(drift, null);
        out.put("memory_index_reconcile" + suffix, drifted.renderIndexBlock(drifted.getStore().loadIndex(MemoryScope.WORKSPACE), locale));
        MemoryTalent nothing = new MemoryTalent(new InMemoryMountSource(), null);
        out.put("memory_index_empty" + suffix, nothing.renderIndexBlock(nothing.getStore().loadIndex(MemoryScope.WORKSPACE), locale));

        // ---- 后台提取提示词 ----
        List<ChatMessage> messages = Arrays.asList(
                ChatMessage.ofUser("记住：这个项目只能用 Java 8"),
                ChatMessage.ofAssistant("好的，已记下。"));
        out.put("memory_extract_prompt" + suffix, norm(new MemoryExtraction(both.getStore()).buildPrompt(messages, locale)));
        MemoryTalent blank = new MemoryTalent(new InMemoryMountSource(), null);
        out.put("memory_extract_prompt_empty" + suffix, norm(new MemoryExtraction(blank.getStore()).buildPrompt(messages, locale)));
        out.put("memory_extract_denied" + suffix, new MemoryExtraction(both.getStore()).checkCall("write", "src/App.java", locale));
        out.put("memory_extract_system" + suffix, MemoryExtractor.definitionOf(locale).getSystemPrompt());

        // ---- /memory 命令（按启用的目录生成；参数作为补充要求） ----
        MemoryCommand bothCmd = new MemoryCommand(MemoryExtension.builder().workspaceSource(workspace()).userSource(user()).build());
        MemoryCommand wsCmd = new MemoryCommand(MemoryExtension.builder().workspaceSource(workspace()).build());
        out.put("memory_command_description" + suffix, bothCmd.description(locale) + "\n" + String.join("\n", bothCmd.examples(locale)));
        out.put("memory_command_prompt_both" + suffix, bothCmd.renderPrompt(locale, null));
        out.put("memory_command_prompt_workspace" + suffix, wsCmd.renderPrompt(locale, " 删掉关于 JDK 的记忆 "));
        return out;
    }
}
