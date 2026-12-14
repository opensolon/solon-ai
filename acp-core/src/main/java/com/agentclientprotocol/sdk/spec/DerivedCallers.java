/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.spec;

import java.util.Map;

import com.agentclientprotocol.sdk.identity.AcpIdentity;
import org.jspecify.annotations.Nullable;

/**
 * Adds the caller derived from a signed-in user ({@link AcpCaller#of(AcpIdentity)}) to the
 * messages a person sends, unless they name a caller already: the session requests a client sends
 * for a user, and the permission and elicitation answers a user gives. Other messages, and params
 * that are not the SDK's records (a map an application built itself), are sent as given.
 */
final class DerivedCallers {

	private DerivedCallers() {
	}

	/**
	 * Returns {@code message} with the caller of {@code identity} in its {@code _meta}, or
	 * {@code message} itself when there is no identity, the message names a caller, or it is not one
	 * that carries a caller.
	 * @param message the params of a request, or the result of a response
	 * @param identity who sends it, or null
	 * @return the message to send
	 */
	static Object withCaller(Object message, @Nullable AcpIdentity identity) {
		if (identity == null) {
			return message;
		}
		AcpCaller caller = AcpCaller.of(identity);
		Object derived = withSetupCaller(message, caller);
		if (derived == null) {
			derived = withResumeCaller(message, caller);
		}
		if (derived == null) {
			derived = withAnswerCaller(message, caller);
		}
		return (derived != null) ? derived : message;
	}

	/** The requests that start or continue a conversation (prompt, new, load); null for another message. */
	private static @Nullable Object withSetupCaller(Object message, AcpCaller caller) {
		if (message instanceof AcpSchema.PromptRequest) {
			AcpSchema.PromptRequest r = (AcpSchema.PromptRequest) message;
			if (!names(r.meta())) {
				return new AcpSchema.PromptRequest(r.sessionId(), r.prompt(), caller.addToMeta(r.meta()));
			}
		}
		else if (message instanceof AcpSchema.NewSessionRequest) {
			AcpSchema.NewSessionRequest r = (AcpSchema.NewSessionRequest) message;
			if (!names(r.meta())) {
				return new AcpSchema.NewSessionRequest(r.cwd(), r.mcpServers(), r.additionalDirectories(),
						caller.addToMeta(r.meta()));
			}
		}
		else if (message instanceof AcpSchema.LoadSessionRequest) {
			AcpSchema.LoadSessionRequest r = (AcpSchema.LoadSessionRequest) message;
			if (!names(r.meta())) {
				return new AcpSchema.LoadSessionRequest(r.sessionId(), r.cwd(), r.mcpServers(),
						r.additionalDirectories(), caller.addToMeta(r.meta()));
			}
		}
		return null;
	}

	/** The requests that reopen or copy a session (resume, fork); null for another message. */
	private static @Nullable Object withResumeCaller(Object message, AcpCaller caller) {
		if (message instanceof AcpSchema.ResumeSessionRequest) {
			AcpSchema.ResumeSessionRequest r = (AcpSchema.ResumeSessionRequest) message;
			if (!names(r.meta())) {
				return new AcpSchema.ResumeSessionRequest(r.sessionId(), r.cwd(), r.mcpServers(),
						r.additionalDirectories(), caller.addToMeta(r.meta()));
			}
		}
		else if (message instanceof AcpSchema.ForkSessionRequest) {
			AcpSchema.ForkSessionRequest r = (AcpSchema.ForkSessionRequest) message;
			if (!names(r.meta())) {
				return new AcpSchema.ForkSessionRequest(r.sessionId(), r.cwd(), r.mcpServers(),
						r.additionalDirectories(), caller.addToMeta(r.meta()));
			}
		}
		return null;
	}

	/** The answers a person gives (permission, elicitation); null for another message. */
	private static @Nullable Object withAnswerCaller(Object message, AcpCaller caller) {
		if (message instanceof AcpSchema.RequestPermissionResponse) {
			AcpSchema.RequestPermissionResponse r = (AcpSchema.RequestPermissionResponse) message;
			if (!names(r.meta())) {
				return new AcpSchema.RequestPermissionResponse(r.outcome(), caller.addToMeta(r.meta()));
			}
		}
		else if (message instanceof AcpSchema.CreateElicitationResponse) {
			AcpSchema.CreateElicitationResponse r = (AcpSchema.CreateElicitationResponse) message;
			if (!names(r.meta())) {
				return new AcpSchema.CreateElicitationResponse(r.action(), r.content(), caller.addToMeta(r.meta()));
			}
		}
		return null;
	}

	private static boolean names(@Nullable Map<String, Object> meta) {
		return meta != null && meta.containsKey(AcpCaller.META_KEY);
	}

}
