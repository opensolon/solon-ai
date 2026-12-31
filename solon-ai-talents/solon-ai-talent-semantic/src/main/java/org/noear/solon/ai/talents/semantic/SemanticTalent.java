/* Copyright 2017-2026 noear.org and authors. Licensed under the Apache License, Version 2.0. */
package org.noear.solon.ai.talents.semantic;

import org.noear.solon.ai.annotation.ToolMapping;
import org.noear.solon.ai.chat.prompt.Prompt;
import org.noear.solon.ai.chat.talent.AbsTalent;
import org.noear.solon.ai.chat.tool.FunctionTool;
import org.noear.solon.ai.chat.tool.ToolResult;
import org.noear.solon.ai.i18n.AiI18n;
import org.noear.solon.ai.talents.semantic.model.SemanticConcept;
import org.noear.solon.ai.talents.semantic.resolve.DefaultSemanticResolver;
import org.noear.solon.annotation.Param;
import org.noear.solon.lang.Preview;

import java.util.Collection;
import java.util.Collections;
import java.util.Objects;

/**
 * 仅提供可信业务定义，不执行公式或业务动作。首次挂载或读取时冻结配置。
 * @since 4.3.0
 */
@Preview("4.3.0")
public final class SemanticTalent extends AbsTalent {
    private final SemanticModel.Builder glossary;
    private SemanticModel model;
    private SemanticMode mode = SemanticMode.AUTO;
    private int budget = 6000;
    private int depth = 1;
    private int limit = 8;
    private boolean dynamic;
    private DefaultSemanticResolver resolver;
    private volatile SemanticRenderer renderer;

    public SemanticTalent() {
        glossary = SemanticModel.builder();
    }

    public SemanticTalent(SemanticModel model) {
        glossary = null;
        this.model = Objects.requireNonNull(model);
    }

    private void configuring() {
        if (renderer != null) throw new IllegalStateException("SemanticTalent is already mounted");
    }

    /** 简易术语表入口，与传入完整模型的构造方式二选一。 */
    public synchronized SemanticTalent term(String name, String definition) {
        configuring();
        if (glossary == null) throw new IllegalStateException("Use SemanticModel.builder() to add terms");
        if (definition == null || definition.trim().isEmpty()) throw new IllegalArgumentException("Missing definition");
        glossary.term(name, t -> t.description(definition));
        return this;
    }

    /** 加载策略，默认 AUTO。 */
    public synchronized SemanticTalent mode(SemanticMode value) {
        configuring();
        mode = Objects.requireNonNull(value);
        return this;
    }

    /** 单次指令或工具结果的字符预算，默认 6000，至少 128。 */
    public synchronized SemanticTalent maxContextLength(int value) {
        configuring();
        if (value < 128) throw new IllegalArgumentException("maxContextLength < 128");
        budget = value;
        return this;
    }

    /** 动态模式关系扩展跳数，默认 1，设为 0 关闭扩展。 */
    public synchronized SemanticTalent maxDepth(int value) {
        configuring();
        if (value < 0) throw new IllegalArgumentException("maxDepth < 0");
        depth = value;
        return this;
    }

    /** 动态模式最多选取的实体数，默认 8。 */
    public synchronized SemanticTalent maxEntities(int value) {
        configuring();
        if (value < 1) throw new IllegalArgumentException("maxEntities < 1");
        limit = value;
        return this;
    }

    private void init() {
        if (renderer != null) return;
        synchronized (this) {
            if (renderer != null) return;
            if (glossary != null) model = glossary.build();
            SemanticRenderer view = new SemanticRenderer(model);
            if (mode == SemanticMode.FULL && view.full.length() > budget) {
                throw new IllegalArgumentException("FULL exceeds maxContextLength; use AUTO or increase budget");
            }
            dynamic = mode == SemanticMode.DYNAMIC || view.full.length() > budget;
            resolver = new DefaultSemanticResolver(model, depth, limit);
            renderer = view;
        }
    }

    @Override
    public void onAttach(Prompt prompt) {
        init();
    }

    @Override
    public String description(Prompt prompt) {
        return AiI18n.isChinese(AiI18n.localeOf(prompt)) ? "业务概念、关系与指标口径" : "Business definitions, relationships and metrics";
    }

    @Override
    public String getInstruction(Prompt prompt) {
        init();
        if (!dynamic) return renderer.full;
        return renderer.render(resolver.resolve(prompt == null ? null : prompt.getUserContent()), budget,
                AiI18n.isChinese(AiI18n.localeOf(prompt)));
    }

    @Override
    public Collection<FunctionTool> getTools(Prompt prompt) {
        init();
        return dynamic ? getToolAry() : Collections.emptyList();
    }

    @ToolMapping(name = "semantic_search", description = "按业务名称、别名或问题搜索概念，返回候选 ID 和名称。")
    public ToolResult search(@Param("keyword") String keyword, String __locale) {
        init();
        boolean zh = AiI18n.isChinese(AiI18n.toLocale(__locale));
        if (keyword == null || keyword.trim().isEmpty()) return ToolResult.error(zh ? "缺少关键词" : "Missing keyword");
        StringBuilder out = new StringBuilder();
        int count = 0;
        for (String id : resolver.search(keyword).getIds()) {
            SemanticConcept c = model.getConcepts().get(id);
            String line = c.getKind() + " " + id + ": " + c.getName() + "\n";
            if (++count > 20 || out.length() + line.length() > budget - 10) {
                out.append("...\n");
                break;
            }
            out.append(line);
        }
        return ToolResult.success(out.length() == 0 ? "[]" : out.toString());
    }

    @ToolMapping(name = "semantic_describe", description = "按概念 ID 查询定义；若有 nextOffset，须以相同 ID 继续读完再使用。")
    public ToolResult describe(@Param("id") String id,
                               @Param(value = "offset", required = false, description = "上次结果的 nextOffset，首次省略") Integer offset,
                               String __locale) {
        init();
        boolean zh = AiI18n.isChinese(AiI18n.toLocale(__locale));
        String block = renderer.describe(id);
        if (block == null) return ToolResult.error(zh ? "未找到概念" : "Unknown concept");
        int start = offset == null ? 0 : offset;
        if (start < 0 || start >= block.length() || Character.isLowSurrogate(block.charAt(start))) {
            return ToolResult.error(zh ? "无效的偏移量" : "Invalid offset");
        }
        if (block.length() - start <= budget) return ToolResult.success(block.substring(start));

        // 预留续读标记，优先在属性之间分页，不拆开代理对。
        int end = start + budget - 24;
        int newline = block.lastIndexOf('\n', end - 1);
        if (newline >= start) end = newline + 1;
        if (Character.isLowSurrogate(block.charAt(end))) end--;
        return ToolResult.success(block.substring(start, end) + "\nnextOffset=" + end);
    }
}
