/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.util;

import java.util.concurrent.Callable;
import java.util.function.Supplier;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

/**
 * The Reactor context of the message a synchronous handler is running for, held on the handler's
 * thread for the length of the call. A synchronous handler is plain code on a thread of its own,
 * outside the Reactor chain that delivered its message, so what that chain carried in its context
 * (who the message is for, which reply a permission answer completes) would stop at the thread
 * boundary. The SDK's synchronous wrappers run each handler through {@link #call}, and the blocking
 * calls the handler makes ({@code SyncCalls.block}) write {@link #current()} back into the
 * subscription they block on, so the chain continues across the handler.
 *
 * <p>Internal to the SDK; not part of its API.
 */
public final class HandlerContexts {

	private static final ThreadLocal<ContextView> CURRENT = new ThreadLocal<>();

	private HandlerContexts() {
	}

	/**
	 * Runs {@code call} with {@code context} as this thread's handler context, and restores the
	 * context this thread had before when it returns or throws.
	 * @param <T> the result type
	 * @param context the context to hold
	 * @param call what to run
	 * @return what {@code call} returns
	 * @throws Exception what {@code call} throws
	 */
	public static <T> T call(ContextView context, Callable<T> call) throws Exception {
		ContextView previous = CURRENT.get();
		CURRENT.set(context);
		try {
			return call.call();
		}
		finally {
			if (previous != null) {
				CURRENT.set(previous);
			}
			else {
				CURRENT.remove();
			}
		}
	}

	/**
	 * Calls {@code call} with {@code context} as this thread's handler context, as {@link #call}
	 * does, for a call that throws no checked exception: the assembly of a reactive handler's
	 * {@code Mono}, for one.
	 * @param <T> the result type
	 * @param context the context to hold
	 * @param call what to call
	 * @return what {@code call} returns
	 */
	public static <T> T supply(ContextView context, Supplier<T> call) {
		try {
			return call(context, call::get);
		}
		catch (RuntimeException | Error e) {
			throw e;
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * Runs a synchronous handler on {@code scheduler}, guarded as {@link HandlerFailures#guard}
	 * guards it, with the Reactor context of the subscription held for it ({@link #call}).
	 * @param <T> the result type
	 * @param scheduler where the handler runs; it may block there
	 * @param handler the handler
	 * @return a {@code Mono} that runs the handler when subscribed
	 */
	public static <T> Mono<T> onScheduler(Scheduler scheduler, Callable<T> handler) {
		return Mono.deferContextual(context -> Mono
			.fromCallable(HandlerFailures.guard(() -> call(context, handler)))
			.subscribeOn(scheduler));
	}

	/**
	 * Returns this thread's handler context.
	 * @return the context held by the innermost {@link #call} running on this thread, or an empty
	 * context outside one
	 */
	public static ContextView current() {
		ContextView context = CURRENT.get();
		return (context != null) ? context : Context.empty();
	}

}
