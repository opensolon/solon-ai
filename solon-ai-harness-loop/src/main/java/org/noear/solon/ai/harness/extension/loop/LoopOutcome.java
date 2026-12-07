/*
 * Copyright 2017-2026 noear.org and authors
 * Licensed under the Apache License, Version 2.0.
 */
package org.noear.solon.ai.harness.extension.loop;

import org.noear.solon.ai.harness.inbox.RoundResult;

import java.util.Locale;

/**
 * 程序轮结局在 loop 调度器中的映射。
 *
 * @author noear
 * @since 4.2.0
 */
final class LoopOutcome {
    enum Kind {DONE, SKIP, FAILED}

    private final Kind kind;
    private final String text;
    private final Exception error;

    private LoopOutcome(Kind kind, String text, Exception error) {
        this.kind = kind;
        this.text = text;
        this.error = error;
    }

    static LoopOutcome from(RoundResult result) {
        switch (result.getReason()) {
            case COMPLETED:
                return new LoopOutcome(Kind.DONE, result.getFinalText() == null ? "" : result.getFinalText(), null);
            case FAILED:
                if (result.isStarted()) {
                    Throwable cause = result.getError();
                    Exception error = cause instanceof Exception ? (Exception) cause
                            : new IllegalStateException(cause == null ? "program round failed" : cause.toString(), cause);
                    return new LoopOutcome(Kind.FAILED, null, error);
                }
                break;
            default:
                break;
        }
        String cause = result.getDropCause();
        return new LoopOutcome(Kind.SKIP, cause == null ? result.getReason().name().toLowerCase(Locale.ROOT) : cause, null);
    }

    String getText() {
        return text;
    }

    Kind kind() {
        return kind;
    }

    Exception error() {
        return error;
    }
}
