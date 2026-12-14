/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.identity;

import org.jspecify.annotations.Nullable;

/**
 * Decides whether a user may act on an ACP session: the check an agent runs before every
 * session-scoped request (any {@code session/} method whose params name a {@code sessionId}:
 * {@code session/prompt}, {@code session/load}, {@code session/close} and the rest) and before
 * {@code session/cancel}, and for each session of a {@code session/list} answer, which lists only
 * the sessions it permits (asked with method {@code session/list}). The agent records the identity
 * of the {@code session/new} (and {@code session/fork}) request that created a session as its owner
 * ({@link AcpSessionOwners}).
 *
 * <p>A denied request is answered with JSON-RPC error {@code -32002} (Resource not found) and data
 * {@code {"sessionId": ...}}, and its handler is not called; a denied {@code session/cancel} is
 * dropped with a WARN log. To the caller a session it may not use looks like one that does not
 * exist, so the answer does not tell who owns which session id.
 *
 * <p>The default, {@link #ownerOnly()}, admits the session's owner (issuer and subject equal), and
 * anyone when the session has no recorded owner: created without an identity (over stdio, or by an
 * unauthenticated request), or not created through this agent (a session the application stored
 * and a client now loads). An application whose people share a conversation, such as a claims desk
 * where a supervisor answers an adjuster's session, plugs in its own membership:
 *
 * <pre>{@code
 * AcpSessionAccess members = (sessionId, method, owner, identity) ->
 *     owner == null || owner.equals(identity) || desk.isMember(sessionId, identity);
 * }</pre>
 *
 * @author Mark Pollack
 * @since 0.83.0
 */
@FunctionalInterface
public interface AcpSessionAccess {

	/**
	 * Returns whether {@code identity} may send {@code method} for session {@code sessionId}.
	 * Called on the transport's thread before the handler; keep it quick and never block.
	 * @param sessionId the session the request names
	 * @param method the ACP method, such as {@code session/prompt} or {@code session/cancel}
	 * @param owner who created the session, or null when no owner is recorded
	 * @param identity who sends the request, or null for no one
	 * @return true to let the request through
	 */
	boolean permits(String sessionId, String method, @Nullable AcpIdentity owner, @Nullable AcpIdentity identity);

	/**
	 * The default check: a session's owner may act on it, and so may anyone when it has no
	 * recorded owner. A request with no identity on an owned session is denied.
	 * @return the check
	 */
	static AcpSessionAccess ownerOnly() {
		return (sessionId, method, owner, identity) -> owner == null || owner.equals(identity);
	}

	/**
	 * A check that admits everyone: the behaviour of an agent before session ownership existed.
	 * @return the check
	 */
	static AcpSessionAccess anyone() {
		return (sessionId, method, owner, identity) -> true;
	}

}
