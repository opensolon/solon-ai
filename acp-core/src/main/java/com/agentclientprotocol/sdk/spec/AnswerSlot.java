/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.spec;

import java.util.Optional;

import com.agentclientprotocol.sdk.identity.AcpIdentity;
import com.agentclientprotocol.sdk.identity.AcpIdentityCapture;
import org.jspecify.annotations.Nullable;
import reactor.util.context.ContextView;

/**
 * Where the client's answer to one request from the agent records who gave it: the client session
 * puts a fresh slot into the Reactor context of the request's handler, an {@link AcpReply} the
 * handler returns fills it, and the session sends the response with that identity beside it.
 */
final class AnswerSlot {

	/** The Reactor context key of the slot. */
	static final Object KEY = AnswerSlot.class;

	/** The client's capture, which an {@link AcpReply} completed without an identity asks. */
	private final @Nullable AcpIdentityCapture capture;

	private volatile @Nullable AcpIdentity answerer;

	AnswerSlot(@Nullable AcpIdentityCapture capture) {
		this.capture = capture;
	}

	/** The slot in a handler's context, if the client session put one there. */
	static Optional<AnswerSlot> in(ContextView context) {
		Object slot = context.getOrDefault(KEY, null);
		return (slot instanceof AnswerSlot) ? Optional.of((AnswerSlot) slot) : Optional.empty();
	}

	@Nullable AcpIdentityCapture capture() {
		return this.capture;
	}

	void answeredBy(@Nullable AcpIdentity identity) {
		this.answerer = identity;
	}

	@Nullable AcpIdentity answerer() {
		return this.answerer;
	}

}
