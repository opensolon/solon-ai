/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.spec;

import org.jspecify.annotations.Nullable;

/**
 * The text helpers of the spec package. They live in a class, not as private methods of
 * {@link AcpTransport}: a private static interface method is Java 9, and the SDK builds for
 * Java 8.
 */
final class Texts {

	private Texts() {
	}

	/**
	 * Returns the first line of a message, for a protocol error's data: a stack trace's first line
	 * is its type and message, which is what a peer logs.
	 * @param message the message, or null
	 * @return the first line, or null when there is no message
	 */
	static @Nullable String firstLine(@Nullable String message) {
		if (message == null) {
			return null;
		}
		int end = message.indexOf('\n');
		return end < 0 ? message : message.substring(0, end);
	}

}
