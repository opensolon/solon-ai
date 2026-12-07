/*
 * Copyright 2017-2026 noear.org and authors
 * Licensed under the Apache License, Version 2.0 (https://www.apache.org/licenses/LICENSE-2.0).
 */
package org.noear.solon.ai.harness.inbox;

import org.noear.solon.lang.Internal;
import org.noear.solon.lang.Nullable;
import org.noear.solon.lang.Preview;

import java.util.Objects;

/**
 * 一次程序轮投递。链式配置返回新值，可安全复用原对象。
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
public final class ProgramRound {
    public enum WhenBusy { REQUEUE, DROP }
    public enum WhenUnclaimed { RUN_HEADLESS, SKIP }

    @FunctionalInterface
    public interface Renderer {
        /** 派发时在会话锁外执行。返回 null 表示已过期或无内容。 */
        @Nullable Rendered render();
    }

    private final String channel;
    private final Renderer renderer;
    private final String coalesceKey;
    private final WhenBusy whenBusy;
    private final WhenUnclaimed whenUnclaimed;

    private ProgramRound(String channel, Renderer renderer, String coalesceKey, WhenBusy whenBusy, WhenUnclaimed whenUnclaimed) {
        this.channel = channel;
        this.renderer = renderer;
        this.coalesceKey = coalesceKey;
        this.whenBusy = whenBusy;
        this.whenUnclaimed = whenUnclaimed;
    }

    public static ProgramRound of(String channel, Renderer renderer) {
        if (Objects.requireNonNull(channel, "channel").trim().isEmpty()) {
            throw new IllegalArgumentException("channel is empty");
        }
        return new ProgramRound(channel, Objects.requireNonNull(renderer, "renderer"), null, WhenBusy.REQUEUE, WhenUnclaimed.RUN_HEADLESS);
    }

    /** 同一会话、同一来源通道、同键的排队条目共享先投递者的结果。 */
    public ProgramRound coalesce(@Nullable String key) {
        return new ProgramRound(channel, renderer, key, whenBusy, whenUnclaimed);
    }

    public ProgramRound whenBusy(WhenBusy value) {
        return new ProgramRound(channel, renderer, coalesceKey, Objects.requireNonNull(value, "whenBusy"), whenUnclaimed);
    }

    public ProgramRound whenUnclaimed(WhenUnclaimed value) {
        return new ProgramRound(channel, renderer, coalesceKey, whenBusy, Objects.requireNonNull(value, "whenUnclaimed"));
    }

    @Internal
    public String channel() {
        return channel;
    }

    @Internal
    public Renderer renderer() {
        return renderer;
    }

    @Internal
    public String coalesceKey() {
        return coalesceKey;
    }

    @Internal
    public WhenBusy whenBusy() {
        return whenBusy;
    }

    @Internal
    public WhenUnclaimed whenUnclaimed() {
        return whenUnclaimed;
    }
}
