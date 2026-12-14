/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.util;

import org.jspecify.annotations.Nullable;

/**
 * The two {@code String} methods this SDK needs from Java 11, written out so the Java 8 build
 * compiles against the Java 8 API: {@link String#isBlank()} and {@link String#strip()}.
 */
public final class Strings {

	private Strings() {
	}

	/**
	 * Returns whether the text is empty or holds only whitespace, as {@code String.isBlank()} does
	 * on Java 11.
	 * @param text the text
	 * @return true for an empty or whitespace-only text
	 */
	public static boolean isBlank(@Nullable String text) {
		return text == null || text.trim().isEmpty();
	}

	/**
	 * Returns the text without its leading and trailing whitespace, as {@code String.strip()} does
	 * on Java 11.
	 * @param text the text
	 * @return the stripped text
	 */
	public static String strip(String text) {
		return text.trim();
	}

	/**
	 * Returns the text without its leading whitespace, as {@code String.stripLeading()} does on
	 * Java 11.
	 * @param text the text
	 * @return the text without leading whitespace
	 */
	public static String stripLeading(String text) {
		int start = 0;
		while (start < text.length() && Character.isWhitespace(text.charAt(start))) {
			start++;
		}
		return text.substring(start);
	}

}
