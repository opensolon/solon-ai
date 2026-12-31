/* Copyright 2017-2026 noear.org and authors. Licensed under the Apache License, Version 2.0. */
package org.noear.solon.ai.talents.semantic.resolve;

import org.noear.solon.lang.Preview;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/** 请求级候选，按优先级存放概念 ID；不持有用户输入或会话。 */
@Preview("4.3.0")
public final class SemanticContext {
    private final List<String> ids;
    private final List<String> ambiguities;

    public SemanticContext(Collection<String> ids, Collection<String> ambiguities) {
        this.ids = Collections.unmodifiableList(new ArrayList<>(ids));
        this.ambiguities = Collections.unmodifiableList(new ArrayList<>(ambiguities));
    }

    public List<String> getIds() {
        return ids;
    }

    public List<String> getAmbiguities() {
        return ambiguities;
    }
}
