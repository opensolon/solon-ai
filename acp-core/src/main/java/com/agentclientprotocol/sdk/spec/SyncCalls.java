/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.spec;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

import com.agentclientprotocol.sdk.error.AcpException;
import com.agentclientprotocol.sdk.error.AcpTimeoutException;
import com.agentclientprotocol.sdk.util.AcpSchedulers;
import com.agentclientprotocol.sdk.util.HandlerContexts;
import org.jspecify.annotations.Nullable;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;

/**
 * How the SDK's sync API ({@code AcpSyncClient}, {@code AcpSyncAgent}, {@code SyncPromptContext})
 * blocks on a {@code Mono}: failures reach the caller as the SDK's documented exceptions, never as
 * Reactor's internal wrapper. A timeout becomes an {@link AcpTimeoutException} whose cause is the
 * {@link TimeoutException}; an interrupt of the waiting thread (the SDK interrupts a sync handler
 * to cancel it) becomes a {@link CancellationException}, with the thread's interrupt flag set
 * again; any other checked cause becomes an {@link AcpException}. Runtime failures pass through
 * unchanged. On a synchronous handler's thread the {@code Mono} is subscribed with the Reactor
 * context of the message the handler runs for, so a call it makes carries the message's identity.
 * Use it to block on the asynchronous API with the same rules.
 */
public final class SyncCalls {

	private SyncCalls() {
	}

	/**
	 * Blocks until {@code mono} completes.
	 * @param <T> the value type
	 * @param mono what to wait for
	 * @return the value, or null if it completed empty
	 */
	public static <T> @Nullable T block(Mono<T> mono) {
		return block(mono, null);
	}

	/**
	 * Blocks until {@code mono} completes, at most {@code timeout}; when that passes the
	 * {@code Mono} is cancelled and the call throws {@link AcpTimeoutException}.
	 * @param <T> the value type
	 * @param mono what to wait for
	 * @param timeout the longest to wait, or null for no limit of its own
	 * @return the value, or null if it completed empty
	 */
	public static <T> @Nullable T block(Mono<T> mono, @Nullable Duration timeout) {
		try {
			// A handler's blocking call continues its message's chain: who it is for, and the
			// framework's reactive security context (HandlerContexts).
			Mono<T> call = mono.contextWrite(HandlerContexts.current());
			return (timeout != null) ? AcpSchedulers.withTimeout(call, timeout).block() : call.block();
		}
		catch (RuntimeException failure) {
			throw translate(failure);
		}
	}

	private static RuntimeException translate(RuntimeException failure) {
		Throwable cause = Exceptions.unwrap(failure);
		if (cause instanceof TimeoutException) {
			TimeoutException timeout = (TimeoutException) cause;
			return new AcpTimeoutException(timeout);
		}
		if (cause instanceof InterruptedException) {
			Thread.currentThread().interrupt();
			CancellationException cancelled = new CancellationException(
					"Interrupted while waiting for an answer");
			cancelled.initCause(cause);
			return cancelled;
		}
		if (cause instanceof RuntimeException) {
			RuntimeException runtime = (RuntimeException) cause;
			return runtime;
		}
		return new AcpException(cause.toString(), cause);
	}

}
