/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.spec;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.agentclientprotocol.sdk.identity.AcpIdentity;
import com.agentclientprotocol.sdk.identity.AcpSessionOwners;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Session ownership on the agent side: records who created each session, asks the
 * {@link AcpSessionOwners} check before a session-scoped message is handled, and leaves the sessions
 * the caller may not use out of a {@code session/list} answer. A session-scoped
 * message is one of a {@code session/} method, other than {@code session/new} and
 * {@code session/list}, whose params name a {@code sessionId}.
 */
final class SessionGuard {

	private static final Logger logger = LoggerFactory.getLogger(SessionGuard.class);

	private static final String SESSION_ID = "sessionId";

	/** Finds a wire type's {@code sessionId} accessor, once per type. */
	private static final ClassValue<@Nullable Method> SESSION_ID_ACCESSOR = new ClassValue<@Nullable Method>() {
		@Override
		protected @Nullable Method computeValue(Class<?> type) {
			for (Field field : AcpFields.of(type)) {
				if (field.getName().equals(SESSION_ID) && field.getType() == String.class) {
					try {
						return type.getMethod(SESSION_ID);
					}
					catch (NoSuchMethodException e) {
						return null;
					}
				}
			}
			return null;
		}
	};

	private final AcpSessionOwners owners;

	SessionGuard(AcpSessionOwners owners) {
		this.owners = owners;
	}

	/**
	 * Returns the session a message may not act on: the session it names, when the check denies
	 * {@code identity}; null when the message is not session-scoped or is permitted.
	 */
	@Nullable String denied(String method, @Nullable Object params, @Nullable AcpIdentity identity) {
		if (!isSessionScoped(method)) {
			return null;
		}
		String sessionId = sessionIdOf(params);
		if (sessionId == null) {
			return null;
		}
		if (this.owners.permits(sessionId, method, identity)) {
			return null;
		}
		logger.warn("Refused {} on session {} for {}: the session access check denied it", method, sessionId,
				(identity != null) ? identity.subject() : "an unauthenticated request");
		return sessionId;
	}

	/**
	 * Returns the answer as the caller may see it: a {@code session/list} answer holds only the
	 * sessions the check lets {@code identity} use (asked with method {@code session/list}), so a
	 * session the caller may not use is not listed; the next cursor stays, so a page may hold fewer
	 * sessions than the agent listed. Any other answer is returned as it is.
	 */
	Object visible(String method, Object result, @Nullable AcpIdentity identity) {
		if (!AcpSchema.METHOD_SESSION_LIST.equals(method) || !(result instanceof AcpSchema.ListSessionsResponse)) {
			return result;
		}
		AcpSchema.ListSessionsResponse list = (AcpSchema.ListSessionsResponse) result;
		if (list.sessions() == null) {
			return result;
		}
		List<AcpSchema.SessionInfo> visible = list.sessions()
			.stream()
			.filter(session -> this.owners.permits(session.sessionId(), method, identity))
			.collect(Collectors.toList());
		return (visible.size() == list.sessions().size()) ? result
				: new AcpSchema.ListSessionsResponse(visible, list.nextCursor(), list.meta());
	}

	/**
	 * Records what a successful answer changed: the creator of a new or forked session becomes its
	 * owner, and a deleted session's owner is forgotten.
	 */
	void answered(String method, @Nullable Object params, Object result, @Nullable AcpIdentity identity) {
		if (AcpSchema.METHOD_SESSION_NEW.equals(method) || AcpSchema.METHOD_SESSION_FORK.equals(method)) {
			String created = sessionIdOf(result);
			if (created != null && identity != null) {
				this.owners.record(created, identity);
			}
		}
		else if (AcpSchema.METHOD_SESSION_DELETE.equals(method)) {
			String deleted = sessionIdOf(params);
			if (deleted != null) {
				this.owners.remove(deleted);
			}
		}
	}

	private static boolean isSessionScoped(String method) {
		return method.startsWith("session/") && !AcpSchema.METHOD_SESSION_NEW.equals(method)
				&& !AcpSchema.METHOD_SESSION_LIST.equals(method);
	}

	/**
	 * The {@code sessionId} of params or a result: a map's entry, as the JSON transports deliver
	 * them, or a wire type's accessor, as in-process callers and handlers give them.
	 */
	static @Nullable String sessionIdOf(@Nullable Object message) {
		if (message instanceof Map<?, ?>) {
			Map<?, ?> map = (Map<?, ?>) message;
			return (map.get(SESSION_ID) instanceof String) ? (String) map.get(SESSION_ID) : null;
		}
		if (message == null) {
			return null;
		}
		Method accessor = SESSION_ID_ACCESSOR.get(message.getClass());
		if (accessor == null) {
			return null;
		}
		try {
			return (String) accessor.invoke(message);
		}
		catch (ReflectiveOperationException | RuntimeException e) {
			return null;
		}
	}

}
