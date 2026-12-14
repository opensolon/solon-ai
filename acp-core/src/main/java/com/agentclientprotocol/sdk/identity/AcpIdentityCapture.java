/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.identity;

import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

/**
 * Reads the signed-in user from a framework's security context when the application sends: the
 * client side of a framework adapter. Set it on a client builder
 * ({@code AcpClient.sync(transport).identityCapture(capture)}); the framework integrations set it
 * themselves when the framework's security is present. With an in-process transport the identity
 * travels beside each message to the agent, which restores it on the handler's thread
 * ({@link AcpIdentityScope}). Over any transport the client also derives the request's
 * {@link com.agentclientprotocol.sdk.spec.AcpCaller} from it, which does go on the wire.
 *
 * <p>The client asks once per call, when the call starts: a synchronous call on the calling thread,
 * a reactive call when it is subscribed, from its Reactor context first. An identity already in
 * the call's Reactor context ({@link AcpIdentityContext#with}), or the one a handler runs for
 * ({@link AcpIdentityContext#current()}), wins over a capture.
 *
 * <p>A Spring Security capture reads the configured {@code SecurityContextHolderStrategy} in
 * {@link #capture()} and {@code ReactiveSecurityContextHolder} in {@link #capture(ContextView)}; a
 * Quarkus one reads {@code CurrentIdentityAssociation}, a Micronaut one its {@code SecurityService}
 * or {@code PropagatedContext}.
 *
 * @author Mark Pollack
 * @since 0.83.0
 */
public interface AcpIdentityCapture {

	/**
	 * Reads the user from the calling thread's security context. Called on the thread that sends,
	 * synchronously, so a thread-bound context (a servlet request's) is still there.
	 * @return the identity, or null when the thread runs for no authenticated user
	 */
	@Nullable AcpIdentity capture();

	/**
	 * Reads the user from a reactive call's Reactor context, for frameworks that keep security
	 * there (Spring WebFlux). The client prefers its answer to {@link #capture()}'s. The interface's
	 * default finds none.
	 * @param context the Reactor context of the call being subscribed
	 * @return a {@code Mono} emitting the identity, or completing empty when the context holds none
	 */
	default Mono<AcpIdentity> capture(ContextView context) {
		return Mono.empty();
	}

}
