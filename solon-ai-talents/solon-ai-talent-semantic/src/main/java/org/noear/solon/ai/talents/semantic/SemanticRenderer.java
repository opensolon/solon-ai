/* Copyright 2017-2026 noear.org and authors. Licensed under the Apache License, Version 2.0. */
package org.noear.solon.ai.talents.semantic;

import org.noear.solon.ai.talents.semantic.model.SemanticConcept;
import org.noear.solon.ai.talents.semantic.resolve.SemanticContext;

import java.util.LinkedHashMap;
import java.util.Map;

/** 预渲染可信模型；预算不足时按整条定义舍弃并提示补查，不截断公式。 */
final class SemanticRenderer {
    private final Map<String, String> blocks = new LinkedHashMap<>();
    private final String header;
    final String full;

    SemanticRenderer(SemanticModel model) {
        header = "## " + model.getName() + "\n";
        StringBuilder text = new StringBuilder(header);
        if (model.getDescription() != null && !model.getDescription().isEmpty()) text.append(model.getDescription()).append('\n');
        for (SemanticConcept c : model.getConcepts().values()) {
            StringBuilder block = new StringBuilder();
            append(block, c);
            for (SemanticConcept p : c.getProperties()) {
                append(block.append("  "), p);
            }
            blocks.put(c.getId(), block.toString());
            text.append(block);
        }
        full = text.toString();
    }

    private static void append(StringBuilder out, SemanticConcept c) {
        out.append("- ").append(c.getKind()).append(' ').append(c.getId());
        if (!c.getId().equals(c.getName())) out.append(" (").append(c.getName()).append(')');
        if (!c.getAliases().isEmpty()) out.append(" aliases=").append(c.getAliases());
        if (!c.getDescription().isEmpty()) out.append(": ").append(c.getDescription());
        if (!c.getReferences().isEmpty()) out.append(" refs=").append(c.getReferences());
        c.getDetails().forEach((k, v) -> out.append("; ").append(k).append('=').append(v));
        out.append('\n');
    }

    String describe(String id) {
        return blocks.get(id);
    }

    String render(SemanticContext context, int budget, boolean zh) {
        String guide = zh ? "局部定义，缺项用 semantic_search / semantic_describe 补查；歧义先澄清。\n"
                : "Partial: use semantic_search / semantic_describe for gaps. Clarify ambiguous terms.\n";
        StringBuilder text = new StringBuilder(guide);
        if (!context.getAmbiguities().isEmpty()) {
            String warning = (zh ? "歧义：" : "Ambiguous: ") + context.getAmbiguities() + "\n";
            text.append(text.length() + warning.length() <= budget ? warning : (zh ? "存在歧义\n" : "Ambiguous!\n"));
        }
        if (text.length() + header.length() <= budget) text.append(header);
        for (String id : context.getIds()) {
            String block = blocks.get(id);
            if (text.length() + block.length() <= budget) {
                text.append(block);
            } else {
                String ref = "- semantic_describe: " + id + "\n";
                if (text.length() + ref.length() <= budget) text.append(ref);
            }
        }
        return text.toString();
    }
}
