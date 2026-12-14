/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.identity;

import org.jspecify.annotations.Nullable;
import reactor.util.context.Context;

/**
 * Puts the user a message is for into a framework's security context while the agent handles it:
 * the agent side of a framework adapter. Set it on an agent builder
 * ({@code AcpAgent.sync(transport).identityScope(scope)},
 * {@code AcpAgentSupport.builder().identityScope(scope)}); the framework integrations set it
 * themselves when the framework's security is present. Handler code then sees its user the way the
 * framework always shows it: Spring Security's {@code SecurityContextHolder} holds the
 * {@code Authentication}, and method security ({@code @PreAuthorize}) on the agent bean decides on
 * it.
 *
 * <p>A synchronous handler runs inside {@link #open}, on its own thread, and the scope is closed
 * when it returns or throws, also when the message is for no one. A reactive handler's
 * {@code Mono} is subscribed with {@link #contextWith} applied, as are the {@code Mono}s a
 * synchronous handler blocks on through the SDK.
 *
 * <p>A Spring Security scope sets a new context on the configured
 * {@code SecurityContextHolderStrategy} and restores the previous one on close, and writes
 * {@code ReactiveSecurityContextHolder.withAuthentication(..)} in {@link #contextWith}. A Quarkus
 * one activates a request context and sets the {@code SecurityIdentity} on
 * {@code CurrentIdentityAssociation}, and terminates the context on close; a Micronaut one
 * propagates a {@code PropagatedContext} element and closes its scope.
 *
 * @author Mark Pollack
 * @since 0.83.0
 */
public interface AcpIdentityScope {

	/**
	 * Puts {@code identity} into the framework's security context of the calling thread, the
	 * handler's.
	 * @param identity the user the message is for, or null for none: the scope then runs the
	 * handler with an empty security context, so nothing left on a pooled thread leaks into it
	 * @return the scope, which restores the thread's previous security context when closed
	 */
	Scope open(@Nullable AcpIdentity identity);

	/**
	 * Returns {@code context} with {@code identity} added the way the framework's reactive
	 * security reads it. The interface's default returns {@code context} unchanged.
	 * @param context the Reactor context of the handler's subscription
	 * @param identity the user the message is for, or null for none
	 * @return the context to subscribe the handler with
	 */
	default Context contextWith(Context context, @Nullable AcpIdentity identity) {
		return context;
	}

	/**
	 * An open scope: closing it restores what {@link AcpIdentityScope#open} replaced. Closed once,
	 * on the thread that opened it.
	 */
	@FunctionalInterface
	interface Scope extends AutoCloseable {

		/** A scope that has nothing to restore. */
		Scope NONE = () -> {
		};

		/** Restores the thread's previous security context; throws nothing. */
		@Override
		void close();

	}

}
