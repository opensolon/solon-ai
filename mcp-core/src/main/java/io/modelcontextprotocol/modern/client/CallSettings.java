/*
 * Copyright 2026-2026 the original author or authors.
 */

package io.modelcontextprotocol.modern.client;

import io.modelcontextprotocol.modern.McpSchema.ClientCapabilities;
import io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest;
import io.modelcontextprotocol.modern.McpSchema.ElicitUrlRequest;
import io.modelcontextprotocol.modern.McpSchema.ProgressParams;
import io.modelcontextprotocol.util.Assert;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * The settings of one call. A client holds its own settings; a request spec starts from
 * them, and each of its setters replaces one of them for that call.
 *
 * @param callTimeout the bound on the whole call, or {@code null} for none
 * @param progress receives the call's progress, or {@code null} for none; the result
 * waits for what it returns
 * @param meta the application's entries for the call's {@code _meta}
 * @param <A> what the call's input handlers return, as in {@link InputHandlers}
 */
final class CallSettings<A> {

	private final Duration roundTimeout;

	@Nullable private final Duration callTimeout;

	@Nullable private final Function<ProgressParams, Mono<Void>> progress;

	private final Map<String, Object> meta;

	private final InputHandlers<A> handlers;

	CallSettings(Duration roundTimeout, @Nullable Duration callTimeout,
			@Nullable Function<ProgressParams, Mono<Void>> progress, Map<String, Object> meta,
			InputHandlers<A> handlers) {
		this.roundTimeout = roundTimeout;
		this.callTimeout = callTimeout;
		this.progress = progress;
		this.meta = meta;
		this.handlers = handlers;
	}

	Duration roundTimeout() {
		return this.roundTimeout;
	}

	@Nullable Duration callTimeout() {
		return this.callTimeout;
	}

	@Nullable Function<ProgressParams, Mono<Void>> progress() {
		return this.progress;
	}

	Map<String, Object> meta() {
		return this.meta;
	}

	InputHandlers<A> handlers() {
		return this.handlers;
	}

	/**
	 * The capabilities the call declares: the ones its handlers cover.
	 */
	ClientCapabilities capabilities() {
		return this.handlers.capabilities();
	}

	CallSettings<A> withRoundTimeout(Duration roundTimeout) {
		requirePositive(roundTimeout, "roundTimeout");
		return new CallSettings<>(roundTimeout, this.callTimeout, this.progress, this.meta, this.handlers);
	}

	CallSettings<A> withCallTimeout(Duration callTimeout) {
		requirePositive(callTimeout, "callTimeout");
		return new CallSettings<>(this.roundTimeout, callTimeout, this.progress, this.meta, this.handlers);
	}

	CallSettings<A> withProgress(Function<ProgressParams, Mono<Void>> progress) {
		Assert.notNull(progress, "progress must not be null");
		return new CallSettings<>(this.roundTimeout, this.callTimeout, progress, this.meta, this.handlers);
	}

	/**
	 * @throws IllegalArgumentException for keys the client sets itself
	 */
	CallSettings<A> withMeta(Map<String, ?> meta) {
		return new CallSettings<>(this.roundTimeout, this.callTimeout, this.progress,
				RequestMeta.applicationEntries(meta), this.handlers);
	}

	CallSettings<A> withFormElicitation(Function<ElicitFormRequest, ? extends A> handler) {
		return withHandlers(this.handlers.withFormElicitation(handler));
	}

	CallSettings<A> withUrlElicitation(Function<ElicitUrlRequest, ? extends A> handler) {
		return withHandlers(this.handlers.withUrlElicitation(handler));
	}

	private CallSettings<A> withHandlers(InputHandlers<A> handlers) {
		return new CallSettings<>(this.roundTimeout, this.callTimeout, this.progress, this.meta, handlers);
	}

	static Duration requirePositive(Duration duration, String name) {
		Assert.notNull(duration, name + " must not be null");
		Assert.isTrue(!duration.isNegative() && !duration.isZero(), name + " must be positive");
		return duration;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (!(o instanceof CallSettings)) {
			return false;
		}
		CallSettings<?> that = (CallSettings<?>) o;
		return Objects.equals(this.roundTimeout, that.roundTimeout)
				&& Objects.equals(this.callTimeout, that.callTimeout) && Objects.equals(this.progress, that.progress)
				&& Objects.equals(this.meta, that.meta) && Objects.equals(this.handlers, that.handlers);
	}

	@Override
	public int hashCode() {
		return Objects.hash(this.roundTimeout, this.callTimeout, this.progress, this.meta, this.handlers);
	}

	@Override
	public String toString() {
		return "CallSettings[roundTimeout=" + this.roundTimeout + ", callTimeout=" + this.callTimeout + ", progress="
				+ this.progress + ", meta=" + this.meta + ", handlers=" + this.handlers + "]";
	}

}
