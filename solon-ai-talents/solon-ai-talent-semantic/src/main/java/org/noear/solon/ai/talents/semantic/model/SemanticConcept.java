package org.noear.solon.ai.talents.semantic.model;

import org.noear.solon.lang.Preview;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 业务概念的只读快照。ID 必填，名称默认为 ID。属性 ID 在所属实体内唯一。
 *
 * @since 4.3
 */
@Preview("4.3.0")
public final class SemanticConcept {
    private final String id;
    private final String kind;
    private final String name;
    private final String description;
    private final Collection<String> aliases;
    private final Collection<String> references;
    private final Collection<SemanticConcept> properties;
    private final Map<String, String> details;

    private SemanticConcept(Builder<?> b) {
        id = b.id;
        kind = b.kind;
        name = b.name;
        description = b.description;
        aliases = Collections.unmodifiableSet(new LinkedHashSet<>(b.aliases));
        references = Collections.unmodifiableSet(new LinkedHashSet<>(b.references));
        properties = Collections.unmodifiableList(new ArrayList<>(b.properties.values()));
        details = Collections.unmodifiableMap(new LinkedHashMap<>(b.details));
    }

    public String getId() { return id; }
    public String getKind() { return kind; }
    public String getName() { return name; }
    public String getDescription() { return description; }
    public Collection<String> getAliases() { return aliases; }

    /** 按声明顺序返回去重的直接引用 ID，包括时间字段所属的实体。 */
    public Collection<String> getReferences() { return references; }
    public Collection<SemanticConcept> getProperties() { return properties; }
    public Map<String, String> getDetails() { return details; }

    public abstract static class Builder<B extends Builder<B>> {
        private final String kind;
        private final String id;
        private String name;
        private String description = "";
        private final Set<String> aliases = new LinkedHashSet<>();
        final Set<String> references = new LinkedHashSet<>();
        final Map<String, SemanticConcept> properties = new LinkedHashMap<>();
        final Map<String, String> details = new LinkedHashMap<>();

        private Builder(String kind, String id) {
            this.kind = kind;
            this.id = required(id, kind + " id");
            this.name = this.id;
        }

        @SuppressWarnings("unchecked")
        private B self() { return (B) this; }

        public B name(String value) {
            name = required(value, id + ".name");
            return self();
        }

        public B description(String value) {
            description = value == null ? "" : value;
            return self();
        }

        public B alias(String... values) {
            if (values == null) {
                throw new IllegalArgumentException("Required: " + id + ".alias");
            }
            for (String value : values) {
                aliases.add(required(value, id + ".alias"));
            }
            return self();
        }

        public B metadata(String key, Object value) {
            return detail("metadata." + required(key, "metadata key"), value);
        }

        B detail(String key, Object value) {
            String text = required(value, id + "." + key);
            if (details.putIfAbsent(key, text) != null) {
                throw new IllegalArgumentException("Duplicate detail: " + id + "." + key);
            }
            return self();
        }

        B reference(String key, String value) {
            detail(key, value);
            references.add(details.get(key));
            return self();
        }

        /**
         * 构建概念快照。指标必填 formula，动作必填 entity 和 tool，关系必填 source 和 target。
         *
         * @throws IllegalArgumentException 缺少必填项
         */
        public final SemanticConcept build() {
            switch (kind) {
                case "metric": require("formula"); break;
                case "action": require("entity", "tool"); break;
                case "relation": require("source", "target"); break;
            }
            return new SemanticConcept(this);
        }

        private void require(String... keys) {
            for (String key : keys) {
                required(details.get(key), id + "." + key);
            }
        }
    }

    public static final class Entity extends Builder<Entity> {
        public Entity(String id) { super("entity", id); }

        public Entity property(String id, Consumer<Property> config) {
            Property builder = new Property(id);
            config.accept(builder);
            SemanticConcept property = builder.build();
            if (properties.putIfAbsent(property.id, property) != null) {
                throw new IllegalArgumentException("Duplicate property: " + id);
            }
            return this;
        }
    }

    public static final class Property extends Builder<Property> {
        private Property(String id) { super("property", id); }
        public Property type(String v) { return detail("type", v); }
        public Property unit(String v) { return detail("unit", v); }
        public Property value(Object key, Object v) { return detail("value." + required(key, "value key"), v); }
    }

    public static final class Term extends Builder<Term> {
        public Term(String id) { super("term", id); }
        public Term entity(String v) { return reference("entity", v); }
    }

    public static final class Metric extends Builder<Metric> {
        public Metric(String id) { super("metric", id); }
        public Metric entity(String v) { return reference("entity", v); }
        public Metric term(String v) { return reference("term", v); }
        public Metric formula(String v) { return detail("formula", v); }
        public Metric grain(String v) { return detail("grain", v); }
        public Metric unit(String v) { return detail("unit", v); }

        /**
         * 声明时间字段，格式为 {@code entity.property}，按最后一个点分隔。
         * 若显式指定了指标实体，字段必须属于该实体。
         */
        public Metric timeField(String v) {
            String path = required(v, "timeField");
            int dot = path.lastIndexOf('.');
            if (dot <= 0 || dot == path.length() - 1 ||
                    Character.isWhitespace(path.charAt(dot - 1)) || Character.isWhitespace(path.charAt(dot + 1))) {
                throw new IllegalArgumentException("Expected entity.property: " + path);
            }
            detail("timeField", path);
            references.add(path.substring(0, dot));
            return this;
        }

        /** 公式为展示文本，指标依赖显式声明。 */
        public Metric dependsOn(String... ids) {
            if (ids == null) {
                throw new IllegalArgumentException("Required: dependsOn");
            }
            for (String id : ids) {
                String target = required(id, "dependsOn");
                reference("dependsOn." + target, target);
            }
            return this;
        }
    }

    public static final class Relation extends Builder<Relation> {
        public Relation(String id) { super("relation", id); }
        public Relation source(String v) { return reference("source", v); }
        public Relation target(String v) { return reference("target", v); }
        public Relation cardinality(String v) { return detail("cardinality", v); }
        public Relation inverseName(String v) { return detail("inverseName", v); }
    }

    public static final class Action extends Builder<Action> {
        public Action(String id) { super("action", id); }
        public Action entity(String v) { return reference("entity", v); }
        public Action tool(String v) { return detail("tool", v); }
        public Action precondition(String v) { return detail("precondition", v); }
        public Action effect(String v) { return detail("effect", v); }
    }

    private static String required(Object value, String field) {
        String text = value == null ? "" : value.toString().trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Required: " + field);
        }
        return text;
    }
}
