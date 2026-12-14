/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.agent;

import com.agentclientprotocol.sdk.identity.AcpIdentity;
import com.agentclientprotocol.sdk.identity.AcpIdentityContext;
import com.agentclientprotocol.sdk.identity.AcpIdentityScope;
import com.agentclientprotocol.sdk.identity.AcpSessionAccess;
import com.agentclientprotocol.sdk.identity.AcpSessionOwners;
import com.agentclientprotocol.sdk.util.HandlerContexts;
import java.util.Objects;
import java.util.concurrent.Callable;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

/**
 * An agent builder's identity settings: the framework scope that puts a message's user into the
 * framework's security context around each handler, who may act on a session, and where session
 * owners are recorded.
 */
final class IdentitySettings {
	private final @Nullable AcpIdentityScope scope;
	private final @Nullable AcpSessionAccess sessionAccess;
	private final @Nullable AcpSessionOwners sessionOwners;
	/**
	 * @param scope the framework's scope, or null for none
	 * @param sessionAccess who may act on a session, or null for the owners record's own check
	 * @param sessionOwners where owners are recorded, or null for a fresh record per agent
	 */
	public IdentitySettings(@Nullable AcpIdentityScope scope,
			@Nullable AcpSessionAccess sessionAccess,
			@Nullable AcpSessionOwners sessionOwners) {
		this.scope = scope;
		this.sessionAccess = sessionAccess;
		this.sessionOwners = sessionOwners;
	}
	public @Nullable AcpIdentityScope scope() { return scope; }
	public @Nullable AcpSessionAccess sessionAccess() { return sessionAccess; }
	public @Nullable AcpSessionOwners sessionOwners() { return sessionOwners; }

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (o == null || getClass() != o.getClass()) {
			return false;
		}
		IdentitySettings that = (IdentitySettings) o;
		return Objects.equals(this.scope, that.scope)
				&& Objects.equals(this.sessionAccess, that.sessionAccess)
				&& Objects.equals(this.sessionOwners, that.sessionOwners);
	}

	@Override
	public int hashCode() {
		int result = 1;
		result = 31 * result + Objects.hashCode(this.scope);
		result = 31 * result + Objects.hashCode(this.sessionAccess);
		result = 31 * result + Objects.hashCode(this.sessionOwners);
		return result;
	}

	@Override
	public String toString() {
		return "IdentitySettings[scope=" + this.scope
			+ ", sessionAccess=" + this.sessionAccess
			+ ", sessionOwners=" + this.sessionOwners
			+ "]";
	}
	/** No framework scope, the record's own session check, a record of owners per agent. */
	static final IdentitySettings DEFAULTS = new IdentitySettings(null, null, null);

	/**
	 * The owners record an agent is built with: the one given, or a new one, with the check given,
	 * if one was.
	 */
	AcpSessionOwners owners() {
		AcpSessionOwners record = (this.sessionOwners != null) ? this.sessionOwners : new AcpSessionOwners();
		return (this.sessionAccess != null) ? record.withAccess(this.sessionAccess) : record;
	}

	IdentitySettings withScope(AcpIdentityScope scope) {
		return new IdentitySettings(scope, sessionAccess, sessionOwners);
	}

	IdentitySettings withSessionAccess(AcpSessionAccess access) {
		return new IdentitySettings(scope, access, sessionOwners);
	}

	IdentitySettings withSessionOwners(AcpSessionOwners owners) {
		return new IdentitySettings(scope, sessionAccess, owners);
	}

	/**
	 * A reactive handler's {@code Mono}, subscribed with the framework's reactive security context
	 * for the message's identity added to its Reactor context.
	 */
	<T> Mono<T> scoped(Mono<T> handled) {
		AcpIdentityScope current = this.scope;
		if (current == null) {
			return handled;
		}
		return Mono.deferContextual(ctx -> handled
			.contextWrite(context -> current.contextWith(context, AcpIdentityContext.read(ctx).orElse(null))));
	}

	/**
	 * Calls a synchronous handler on the calling thread, the handler's, with the message's identity
	 * in the framework's security context and the message's Reactor context held for the handler
	 * ({@link HandlerContexts}), so the calls it blocks on continue the message's chain. Both are
	 * undone when the handler returns or throws.
	 */
	<T> T call(ContextView context, Callable<T> handler) throws Exception {
		AcpIdentityScope current = this.scope;
		AcpIdentity identity = AcpIdentityContext.read(context).orElse(null);
		try (AcpIdentityScope.Scope ignored = (current != null) ? current.open(identity) : AcpIdentityScope.Scope.NONE) {
			return HandlerContexts.call(context, handler);
		}
	}
}
