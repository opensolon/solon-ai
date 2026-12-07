/*
 * Copyright 2017-2026 noear.org and authors
 * Licensed under the Apache License, Version 2.0 (https://www.apache.org/licenses/LICENSE-2.0).
 */
package org.noear.solon.ai.harness.inbox;

import org.noear.solon.ai.agent.react.ReActTrace;
import org.noear.solon.ai.harness.input.HarnessInput;
import org.noear.solon.lang.Internal;
import org.noear.solon.lang.Preview;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 一次派发尝试所渲染的输入及其领取回调。
 *
 * @author noear
 * @since 4.3.0
 */
@Preview("4.3.0")
public final class Rendered {
    private final HarnessInput input;
    private Runnable admitted;
    private Runnable returned;
    private Consumer<ReActTrace> reasonStart;
    private Supplier<Boolean> validity;

    private Rendered(HarnessInput input) {
        this.input = input;
    }

    public static Rendered of(HarnessInput input) {
        if (Objects.requireNonNull(input, "input").isProgram() == false) {
            throw new IllegalArgumentException("Expected HarnessInput.ofProgram(...) ");
        }
        return new Rendered(input);
    }

    /** 仅在装配出 TASK 后、交给宿主之前执行。 */
    public Rendered onAdmitted(Runnable callback) {
        this.admitted = callback;
        return this;
    }

    /** 本次领取在首次推理之前未能结算时执行，每次尝试最多一次。 */
    public Rendered onReturned(Runnable callback) {
        this.returned = callback;
        return this;
    }

    /** 首次推理才写入正文，并在同一请求上结算领取。 */
    @Internal
    public Rendered onReasonStart(Consumer<ReActTrace> callback) {
        this.reasonStart = Objects.requireNonNull(callback);
        return this;
    }

    @Internal
    public Consumer<ReActTrace> reasonStartCallback() {
        return reasonStart;
    }

    /** 占到受理窗口后、装配前复查是否有效。 */
    public Rendered stillValid(Supplier<Boolean> check) {
        this.validity = check;
        return this;
    }

    @Internal
    public HarnessInput input() {
        return input;
    }

    @Internal
    public Runnable admittedCallback() {
        return admitted;
    }

    @Internal
    public Runnable returnedCallback() {
        return returned;
    }

    @Internal
    public boolean isStillValid() {
        return validity == null || Boolean.TRUE.equals(validity.get());
    }
}
