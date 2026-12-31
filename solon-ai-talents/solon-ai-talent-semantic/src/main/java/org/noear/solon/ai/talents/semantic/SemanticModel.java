package org.noear.solon.ai.talents.semantic;

import org.noear.solon.ai.talents.semantic.model.SemanticConcept;
import org.noear.solon.ai.talents.semantic.model.SemanticConcept.Action;
import org.noear.solon.ai.talents.semantic.model.SemanticConcept.Entity;
import org.noear.solon.ai.talents.semantic.model.SemanticConcept.Metric;
import org.noear.solon.ai.talents.semantic.model.SemanticConcept.Relation;
import org.noear.solon.ai.talents.semantic.model.SemanticConcept.Term;
import org.noear.solon.lang.Preview;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 按声明顺序保存的不可变业务语义模型。概念 ID 在模型内唯一，允许前向引用。
 *
 * @since 4.3
 */
@Preview("4.3.0")
public final class SemanticModel {
    private final String name;
    private final String description;
    private final Map<String, SemanticConcept> concepts;
    private final List<String> warnings;

    private SemanticModel(Builder builder) {
        name = builder.name;
        description = builder.description;
        concepts = Collections.unmodifiableMap(new LinkedHashMap<>(builder.concepts));
        Set<String> done = new HashSet<>();
        Set<String> path = new LinkedHashSet<>();
        List<String> issues = new ArrayList<>();
        checkNames(concepts.values(), "", issues);
        for (SemanticConcept concept : concepts.values()) {
            checkReferences(concept);
            if ("metric".equals(concept.getKind())) {
                checkMetric(concept, path, done);
            } else if (!concept.getProperties().isEmpty()) {
                checkNames(concept.getProperties(), concept.getId() + ".", issues);
            }
        }
        warnings = Collections.unmodifiableList(issues);
    }

    public static Builder builder() { return new Builder(); }
    public String getName() { return name; }
    public String getDescription() { return description; }
    public Map<String, SemanticConcept> getConcepts() { return concepts; }

    /** 返回同一作用域内的名称、别名或 ID 歧义警告，不区分大小写。 */
    public List<String> getWarnings() { return warnings; }

    /** 语义模型构建器，模型名称默认为 {@code default}。 */
    public static final class Builder {
        private String name = "default";
        private String description = "";
        private final Map<String, SemanticConcept> concepts = new LinkedHashMap<>();

        public Builder name(String value) {
            name = value == null || value.trim().isEmpty() ? "default" : value.trim();
            return this;
        }

        public Builder description(String value) {
            description = value == null ? "" : value;
            return this;
        }

        public Builder entity(String id, Consumer<Entity> config) { return add(new Entity(id), config); }
        public Builder term(String id, Consumer<Term> config) { return add(new Term(id), config); }
        public Builder metric(String id, Consumer<Metric> config) { return add(new Metric(id), config); }
        public Builder relation(String id, Consumer<Relation> config) { return add(new Relation(id), config); }
        public Builder action(String id, Consumer<Action> config) { return add(new Action(id), config); }

        private <B extends SemanticConcept.Builder<B>> Builder add(B builder, Consumer<B> config) {
            config.accept(builder);
            SemanticConcept concept = builder.build();
            if (concepts.putIfAbsent(concept.getId(), concept) != null) {
                throw new IllegalArgumentException("Duplicate concept: " + concept.getId());
            }
            return this;
        }

        /**
         * 校验跨概念引用并生成只读快照。
         *
         * @throws IllegalArgumentException 引用无效或指标存在循环依赖
         */
        public SemanticModel build() { return new SemanticModel(this); }
    }

    // 跨概念引用延迟到模型构建时检查，允许前向引用。
    private void checkReferences(SemanticConcept concept) {
        Map<String, String> details = concept.getDetails();
        for (String key : new String[]{"entity", "source", "target", "term"}) {
            if (details.containsKey(key)) {
                resolve(concept, details.get(key), "term".equals(key) ? "term" : "entity");
            }
        }
        String field = details.get("timeField");
        if (field != null) {
            int dot = field.lastIndexOf('.');
            String owner = field.substring(0, dot);
            String property = field.substring(dot + 1);
            SemanticConcept entity = resolve(concept, owner, "entity");
            if (!owner.equals(details.getOrDefault("entity", owner)) ||
                    entity.getProperties().stream().noneMatch(p -> property.equals(p.getId()))) {
                throw new IllegalArgumentException(concept.getId() + ": invalid timeField " + field);
            }
        }
    }

    private SemanticConcept resolve(SemanticConcept from, String id, String kind) {
        SemanticConcept target = concepts.get(id);
        if (target == null || !kind.equals(target.getKind())) {
            throw new IllegalArgumentException(from.getId() + ": expected " + kind + " reference: " + id);
        }
        return target;
    }

    private void checkMetric(SemanticConcept metric, Set<String> path, Set<String> done) {
        String id = metric.getId();
        if (done.contains(id)) {
            return;
        }
        if (!path.add(id)) {
            throw new IllegalArgumentException("Metric cycle: " + String.join(" -> ", path) + " -> " + id);
        }
        metric.getDetails().forEach((key, value) -> {
            if (key.startsWith("dependsOn.")) {
                checkMetric(resolve(metric, value, "metric"), path, done);
            }
        });
        path.remove(id);
        done.add(id);
    }

    private static void checkNames(Collection<SemanticConcept> items, String scope, List<String> issues) {
        Map<String, Set<String>> index = new LinkedHashMap<>();
        for (SemanticConcept item : items) {
            List<String> names = new ArrayList<>(item.getAliases());
            names.add(item.getName());
            names.add(item.getId());
            for (String label : names) {
                index.computeIfAbsent(label.toLowerCase(Locale.ROOT), k -> new LinkedHashSet<>()).add(scope + item.getId());
            }
        }
        index.forEach((label, ids) -> {
            if (ids.size() > 1) {
                issues.add("Ambiguous name: " + label + " -> " + ids);
            }
        });
    }
}
