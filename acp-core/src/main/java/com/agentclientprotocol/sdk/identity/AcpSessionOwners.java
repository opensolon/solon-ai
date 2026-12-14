/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.identity;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import com.agentclientprotocol.sdk.util.Assert;
import org.jspecify.annotations.Nullable;

/**
 * The owner of each ACP session an agent created, the identity of the {@code session/new} or
 * {@code session/fork} request it answered, and the {@link AcpSessionAccess} check that decides on
 * later requests with it ({@link #permits}). An agent keeps its own unless the builder is given one; an agent factory that serves
 * many connections shares one between them (the annotated agents' factory does), so a session
 * created on one connection is still owned when another connection loads it. An application that
 * restores sessions from its own storage records their owners here.
 *
 * <p>A session's entry is removed when {@code session/delete} succeeds; a closed session keeps its
 * owner, since a client may load it again. Thread-safe.
 *
 * @author Mark Pollack
 * @since 0.83.0
 */
public final class AcpSessionOwners {

	private final ConcurrentMap<String, AcpIdentity> owners;

	private final AcpSessionAccess access;

	/**
	 * Creates an empty record with the default check, {@link AcpSessionAccess#ownerOnly()}.
	 */
	public AcpSessionOwners() {
		this(AcpSessionAccess.ownerOnly());
	}

	/**
	 * Creates an empty record with the given check.
	 * @param access who may act on a session
	 */
	public AcpSessionOwners(AcpSessionAccess access) {
		this(new ConcurrentHashMap<>(), access);
	}

	private AcpSessionOwners(ConcurrentMap<String, AcpIdentity> owners, AcpSessionAccess access) {
		Assert.notNull(access, "The session access check must not be null");
		this.owners = owners;
		this.access = access;
	}

	/**
	 * Returns this record with another check: the same owners, shared, decided on by
	 * {@code access}.
	 * @param access who may act on a session
	 * @return a view of this record with that check
	 */
	public AcpSessionOwners withAccess(AcpSessionAccess access) {
		return new AcpSessionOwners(this.owners, access);
	}

	/**
	 * Returns the check this record decides with.
	 * @return the check
	 */
	public AcpSessionAccess access() {
		return this.access;
	}

	/**
	 * Returns whether {@code identity} may send {@code method} for a session: the check, asked with
	 * the session's recorded owner.
	 * @param sessionId the session
	 * @param method the ACP method
	 * @param identity who sends, or null
	 * @return true to let the request through
	 */
	public boolean permits(String sessionId, String method, @Nullable AcpIdentity identity) {
		return this.access.permits(sessionId, method, this.owners.get(sessionId), identity);
	}

	/**
	 * Returns a session's owner.
	 * @param sessionId the session id
	 * @return the owner, or empty when none is recorded
	 */
	public Optional<AcpIdentity> owner(String sessionId) {
		Assert.notNull(sessionId, "The sessionId must not be null");
		return Optional.ofNullable(this.owners.get(sessionId));
	}

	/**
	 * Records a session's owner, replacing one recorded before; null removes it.
	 * @param sessionId the session id
	 * @param owner the owner, or null for none
	 */
	public void record(String sessionId, @Nullable AcpIdentity owner) {
		Assert.notNull(sessionId, "The sessionId must not be null");
		if (owner != null) {
			this.owners.put(sessionId, owner);
		}
		else {
			this.owners.remove(sessionId);
		}
	}

	/**
	 * Forgets a session's owner.
	 * @param sessionId the session id
	 */
	public void remove(String sessionId) {
		record(sessionId, null);
	}

}
