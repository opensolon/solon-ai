/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.spec;

import java.util.HashSet;
import java.util.Set;

import org.slf4j.Logger;

/**
 * How one session logs the notifications its peer sends that no handler serves. Each session
 * (one connection) has its own. An extension notification ({@code _}-prefixed) is logged at DEBUG,
 * since ACP asks implementations to ignore notifications they do not recognize. A protocol
 * notification is logged at WARN the first time its method arrives, as it usually means a handler
 * was not registered, and at DEBUG after that: a peer may send the same one many times, such as the
 * unstable {@code auth/status_update} an agent sends whenever its sign-in changes.
 *
 * <p>Memory is bounded: the session remembers at most {@value #MAX_METHODS} methods. The method
 * that would exceed that is logged at WARN once more, saying so, and every later method without a
 * handler at DEBUG only, so a peer sending ever new method names grows neither the set nor the
 * WARN output. Only the method is logged, never the params, which can carry personal data.
 */
final class UnhandledNotifications {

	/** The most methods a session remembers having warned about. */
	static final int MAX_METHODS = 64;

	/** What to log for a notification without a handler. */
	enum Report {

		/** The first of its method: WARN. */
		FIRST,

		/** The first method past {@link #MAX_METHODS}: WARN, saying the rest go to DEBUG. */
		FIRST_PAST_LIMIT,

		/** A repeat, an extension, or any method past the limit: DEBUG. */
		DEBUG

	}

	private final Set<String> warned = new HashSet<>();

	private boolean full;

	/**
	 * Logs that a notification of {@code method} arrived and no handler serves it.
	 * @param logger the session's logger
	 * @param method the notification's method
	 */
	void log(Logger logger, String method) {
		if (ExtensionMethods.isExtension(method)) {
			logger.debug("No handler registered for extension notification method: {}", method);
			return;
		}
		switch (report(method)) {
			case FIRST:
				logger.warn("No handler registered for notification method: {} "
						+ "(logged once per method on this connection; repeats at DEBUG)", method);
				break;
			case FIRST_PAST_LIMIT:
				logger.warn("No handler registered for notification method: {}; "
						+ "{} methods without a handler arrived on this connection already, so this and any "
						+ "further one are logged at DEBUG only", method, MAX_METHODS);
				break;
			default:
				logger.debug("No handler registered for notification method: {}", method);
				break;
		}
	}

	/**
	 * Decides what to log for a protocol notification of {@code method} without a handler, and
	 * remembers the method.
	 * @param method the notification's method
	 * @return what to log
	 */
	synchronized Report report(String method) {
		if (this.warned.contains(method)) {
			return Report.DEBUG;
		}
		if (this.warned.size() < MAX_METHODS) {
			this.warned.add(method);
			return Report.FIRST;
		}
		if (!this.full) {
			this.full = true;
			return Report.FIRST_PAST_LIMIT;
		}
		return Report.DEBUG;
	}

}
