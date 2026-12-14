/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.identity;

import java.util.Optional;
import java.util.concurrent.Callable;

import com.agentclientprotocol.sdk.util.Assert;
import com.agentclientprotocol.sdk.util.HandlerContexts;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

/**
 * Where the SDK keeps the {@link AcpIdentity} of the message being sent or handled: in the Reactor
 * context of the message's chain, and, on a synchronous handler's thread, for the length of the
 * handler. Applications rarely need it: a framework adapter fills and reads it. Use it without one
 * to send as a user from plain Java ({@link #callAs}, or {@link #with} on a reactive call), and to
 * read the identity a handler runs for ({@link #current()}).
 *
 * <pre>{@code
 * // in process, without a framework adapter: bob prompts
 * AcpIdentityContext.callAs(AcpIdentity.of("bob"), () -> client.prompt(request));
 * asyncClient.prompt(request).contextWrite(AcpIdentityContext.with(AcpIdentity.of("bob")));
 * }</pre>
 *
 * <p>On the agent side the SDK sets the identity from the transport alone: an inbound message's
 * identity is the one its transport carried beside it, never one taken from a thread or a
 * client's context.
 *
 * @author Mark Pollack
 * @since 0.83.0
 */
public final class AcpIdentityContext {

	/** The Reactor context key of the identity; private to the SDK. */
	private static final Object KEY = AcpIdentityContext.class;

	/**
	 * The value of {@link #KEY} for a call that is sent for no one, as decided: the clients then
	 * read no capture for it, so the thread that happens to send it cannot lend it a user.
	 */
	private static final Object NONE = new Object() {

	};

	private AcpIdentityContext() {
	}

	/**
	 * Returns a Reactor context that carries {@code identity}, for {@code contextWrite} on a call
	 * the SDK sends. An empty context for null.
	 * @param identity the identity, or null for none
	 * @return the context
	 */
	public static ContextView with(@Nullable AcpIdentity identity) {
		return (identity != null) ? Context.of(KEY, identity) : Context.empty();
	}

	/**
	 * Returns {@code context} with {@code identity} put in. For null, the context says that the
	 * call is sent for no one: {@link #read} finds none in it, and {@link #resolve} returns none
	 * without asking a capture, so a call whose sender has been decided keeps it whichever thread
	 * later sends it.
	 * @param context the context
	 * @param identity the identity, or null for no one
	 * @return the new context
	 */
	public static Context put(Context context, @Nullable AcpIdentity identity) {
		return context.put(KEY, (identity != null) ? identity : NONE);
	}

	/**
	 * Reads the identity from a Reactor context.
	 * @param context the context
	 * @return the identity, or empty when the context carries none
	 */
	public static Optional<AcpIdentity> read(ContextView context) {
		Object identity = context.getOrDefault(KEY, null);
		return (identity instanceof AcpIdentity) ? Optional.of((AcpIdentity) identity) : Optional.empty();
	}

	/**
	 * Finds who a call is sent for, the way the SDK's clients do when a call starts: the identity in
	 * the call's Reactor context; else the one the calling thread runs for ({@link #current()});
	 * else, with a capture, the one it reads from the call's Reactor context, or else from the
	 * calling thread, which it reads at once. A context or thread that runs for no one
	 * ({@link #put} or {@link #callAs} with null) finds none and asks no capture. Call it when the
	 * call is subscribed, on the subscribing thread.
	 * @param context the Reactor context of the call
	 * @param capture the client's capture, or null for none
	 * @return a {@code Mono} emitting the identity, or completing empty when there is none
	 */
	public static Mono<AcpIdentity> resolve(ContextView context, @Nullable AcpIdentityCapture capture) {
		Object decided = decided(context);
		if (decided instanceof AcpIdentity) {
			AcpIdentity identity = (AcpIdentity) decided;
			return Mono.just(identity);
		}
		if (decided != null || capture == null) {
			return Mono.empty();
		}
		// Read now: the calling thread's security context may be gone by the time a reactive
		// capture completes.
		AcpIdentity captured = capture.capture();
		Mono<AcpIdentity> reactive = capture.capture(context);
		return (captured != null) ? reactive.defaultIfEmpty(captured) : reactive;
	}

	/**
	 * Finds who a call sent now from this thread is for, outside a Reactor chain, the way the SDK's
	 * clients do for a call that carries no Reactor context: the identity this thread runs for
	 * ({@link #current()}); else, unless the thread runs for no one, the one {@code capture} reads
	 * from this thread. A capture's reactive read is not asked.
	 * @param capture the client's capture, or null for none
	 * @return the identity, or null when there is none
	 */
	public static @Nullable AcpIdentity resolveOnThread(@Nullable AcpIdentityCapture capture) {
		Object decided = HandlerContexts.current().getOrDefault(KEY, null);
		if (decided instanceof AcpIdentity) {
			AcpIdentity identity = (AcpIdentity) decided;
			return identity;
		}
		return (decided != null || capture == null) ? null : capture.capture();
	}

	/**
	 * The identity, or {@link #NONE}, that a call's Reactor context or else the calling thread has
	 * decided on; null when neither has.
	 */
	private static @Nullable Object decided(ContextView context) {
		Object inContext = context.getOrDefault(KEY, null);
		return (inContext != null) ? inContext : HandlerContexts.current().getOrDefault(KEY, null);
	}

	/**
	 * Returns the identity this thread runs for: the one of the synchronous handler running on it,
	 * or of the innermost {@link #callAs} or {@link #runAs}.
	 * @return the identity, or null outside both or when they run for none
	 */
	public static @Nullable AcpIdentity current() {
		return read(HandlerContexts.current()).orElse(null);
	}

	/**
	 * Runs {@code call} on this thread as {@code identity}: {@link #current()} returns it, and
	 * every call the in-process client sends from inside, synchronous or reactive, carries it. With
	 * null, those calls are sent for no one: the client asks no capture for them.
	 * @param <T> the result type
	 * @param identity the identity, or null to run as none
	 * @param call what to run
	 * @return what {@code call} returns
	 * @throws Exception what {@code call} throws
	 */
	public static <T> T callAs(@Nullable AcpIdentity identity, Callable<T> call) throws Exception {
		Assert.notNull(call, "The call must not be null");
		Context context = put(Context.of(HandlerContexts.current()), identity);
		return HandlerContexts.call(context, call);
	}

	/**
	 * Runs {@code task} on this thread as {@code identity}, as {@link #callAs} does.
	 * @param identity the identity, or null to run as none
	 * @param task what to run
	 */
	public static void runAs(@Nullable AcpIdentity identity, Runnable task) {
		Assert.notNull(task, "The task must not be null");
		try {
			callAs(identity, () -> {
				task.run();
				return null;
			});
		}
		catch (RuntimeException e) {
			throw e;
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

}
