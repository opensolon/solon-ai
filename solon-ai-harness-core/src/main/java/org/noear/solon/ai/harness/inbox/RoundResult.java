/*
 * Copyright 2017-2026 noear.org and authors
 * Licensed under the Apache License, Version 2.0 (https://www.apache.org/licenses/LICENSE-2.0).
 */
package org.noear.solon.ai.harness.inbox;

import org.noear.solon.lang.Internal;
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 程序轮结局；started 表示已到达首次推理的结算点。
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3")
public final class RoundResult {
    public enum Reason { COMPLETED, MAX_TURNS, SUSPENDED, CANCELLED, FAILED, DROPPED }

    private final Reason reason;
    private final String dropCause;
    private final boolean started;
    private final String finalText;
    private final long totalTokens;
    private final List<String> succeededTools;
    private final Throwable error;

    @Internal
    public RoundResult(Reason reason, @Nullable String dropCause, boolean started, @Nullable String finalText,
                       long totalTokens, List<String> succeededTools, @Nullable Throwable error) {
        this.reason = reason;
        this.dropCause = dropCause;
        this.started = started;
        this.finalText = finalText;
        this.totalTokens = totalTokens;
        this.succeededTools = Collections.unmodifiableList(new ArrayList<>(succeededTools));
        this.error = error;
    }

    public Reason getReason() {
        return reason;
    }

    @Nullable
    public String getDropCause() {
        return dropCause;
    }

    public boolean isStarted() {
        return started;
    }

    @Nullable
    public String getFinalText() {
        return finalText;
    }

    public long getTotalTokens() {
        return totalTokens;
    }

    public List<String> getSucceededTools() {
        return succeededTools;
    }

    @Nullable
    public Throwable getError() {
        return error;
    }
}
