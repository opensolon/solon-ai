/* Copyright 2017-2026 noear.org and authors. Licensed under the Apache License, Version 2.0. */
package org.noear.solon.ai.talents.semantic.resolve;

import org.noear.solon.ai.talents.semantic.SemanticModel;
import org.noear.solon.ai.talents.semantic.model.SemanticConcept;
import org.noear.solon.lang.Preview;

import java.text.Normalizer;
import java.util.*;

/** 本地词典匹配。索引只在构造时写入，候选和遍历状态均为调用级。 */
@Preview("4.3.0")
public final class DefaultSemanticResolver {
    private final Map<String, SemanticConcept> concepts;
    private final Map<String, Map<String, Integer>> names = new LinkedHashMap<>();
    private final Map<String, List<String>> links = new HashMap<>();
    private int maxNameLength;
    private final int depth;
    private final int limit;

    public DefaultSemanticResolver(SemanticModel model, int depth, int limit) {
        if (depth < 0 || limit < 1) {
            throw new IllegalArgumentException("Invalid depth or entity limit");
        }
        this.concepts = model.getConcepts();
        this.depth = depth;
        this.limit = limit;
        for (SemanticConcept c : concepts.values()) {
            int score = "metric".equals(c.getKind()) ? 100 : "term".equals(c.getKind()) ? 95 : 90;
            index(c, c.getId(), score);
            for (SemanticConcept p : c.getProperties()) {
                index(p, c.getId(), 70);
            }
            if ("relation".equals(c.getKind())) {
                for (String ref : c.getReferences()) {
                    links.computeIfAbsent(ref, k -> new ArrayList<>()).add(c.getId());
                }
            }
        }
    }

    private static String normalize(String s) {
        return Normalizer.normalize(s.trim(), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private void index(SemanticConcept c, String owner, int score) {
        put(c.getId(), owner, score);
        put(c.getName(), owner, score);
        for (String alias : c.getAliases()) {
            put(alias, owner, Math.min(score, 85));
        }
    }

    private void put(String text, String id, int score) {
        if (text != null && !text.trim().isEmpty()) {
            String key = normalize(text);
            maxNameLength = Math.max(maxNameLength, key.length());
            names.computeIfAbsent(key, k -> new LinkedHashMap<>()).merge(id, score, Math::max);
        }
    }

    // 避免 id 命中 paid 等英文单词内部。
    private static boolean word(char c) {
        return c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_';
    }

    // 从左到右取当前位置最长的完整词，跳过已命中的区间。
    private Set<String> matches(String text) {
        Set<String> keys = new LinkedHashSet<>();
        for (int i = 0; i < text.length(); i++) {
            if (i > 0 && word(text.charAt(i - 1)) && word(text.charAt(i))) continue;
            for (int end = Math.min(text.length(), i + maxNameLength); end > i; end--) {
                if (end < text.length() && word(text.charAt(end - 1)) && word(text.charAt(end))) continue;
                String key = text.substring(i, end);
                if (names.containsKey(key)) {
                    keys.add(key);
                    i = end - 1;
                    break;
                }
            }
        }
        return keys;
    }

    /** 仅直接匹配，供探索工具使用，不把邻居当作命中。 */
    public SemanticContext search(String query) {
        return search(query, true);
    }

    private SemanticContext search(String query, boolean partial) {
        String text = query == null ? "" : normalize(query);
        Map<String, Integer> scores = new LinkedHashMap<>();
        List<String> ambiguous = new ArrayList<>();
        if (!text.isEmpty()) {
            Set<String> keys = matches(text);
            if (partial && keys.isEmpty()) {
                for (String key : names.keySet()) {
                    if (key.contains(text)) keys.add(key);
                }
            }
            for (String key : keys) {
                Map<String, Integer> hits = names.get(key);
                if (hits.size() > 1) ambiguous.add(key);
                hits.forEach((id, weight) -> scores.merge(id, weight * 1000 + Math.min(999, key.length()), Math::max));
            }
            if (scores.isEmpty()) {
                for (SemanticConcept c : concepts.values()) {
                    if (c.getDescription() != null && normalize(c.getDescription()).contains(text)) {
                        scores.put(c.getId(), 30);
                    }
                }
            }
        }
        List<String> ids = new ArrayList<>(scores.keySet());
        ids.sort(Comparator.comparingInt((String id) -> scores.get(id)).reversed());
        return new SemanticContext(ids, ambiguous);
    }

    public SemanticContext resolve(String query) {
        SemanticContext hits = search(query, false);
        Set<String> selected = new LinkedHashSet<>();
        Set<String> entities = new LinkedHashSet<>();
        List<String> roots = hits.getIds();
        // 对每个直接命中优先补全依赖；关系扩展最后进行，按层去重。
        for (int level = 0; !roots.isEmpty(); level++) {
            List<String> next = new ArrayList<>();
            for (String root : roots) {
                Deque<String> queue = new ArrayDeque<>();
                queue.add(root);
                while (!queue.isEmpty()) {
                    String id = queue.remove();
                    if (selected.contains(id)) continue;
                    SemanticConcept c = concepts.get(id);
                    if ("entity".equals(c.getKind())) {
                        if (entities.size() >= limit) continue;
                        entities.add(id);
                        if (level < depth) next.addAll(links.getOrDefault(id, Collections.emptyList()));
                    } else if ("relation".equals(c.getKind())) {
                        long extra = c.getReferences().stream().distinct().filter(ref -> !entities.contains(ref)).count();
                        if (extra + entities.size() > limit) continue;
                    }
                    selected.add(id);
                    queue.addAll(c.getReferences());
                }
            }
            roots = next;
        }
        return new SemanticContext(selected, hits.getAmbiguities());
    }
}
