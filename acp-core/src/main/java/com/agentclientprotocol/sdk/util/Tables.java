/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.util;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Builds a small map literal without {@code Map.of}, which is Java 9: the SDK's main sources
 * target Java 8.
 *
 * <p>The order given is kept, because these tables are wire tables whose order is part of what
 * they say (which handler a method name resolves to first) and because a stable order keeps the
 * diagnostic a duplicate produces readable.
 *
 * @author Mark Pollack
 */
public final class Tables {

	private Tables() {
	}

	/**
	 * Returns an unmodifiable map of the given key and value pairs, in the order given.
	 * @param keysAndValues the first key, its value, the second key, its value, and so on
	 * @param <K> the key type
	 * @param <V> the value type
	 * @return the map
	 * @throws IllegalArgumentException for an odd number of arguments
	 */
	public static <K, V> Map<K, V> of(Object... keysAndValues) {
		if (keysAndValues.length % 2 != 0) {
			throw new IllegalArgumentException("An even number of arguments: key, value, key, value");
		}
		Map<K, V> table = new LinkedHashMap<>();
		for (int i = 0; i < keysAndValues.length; i += 2) {
			@SuppressWarnings("unchecked")
			K key = (K) keysAndValues[i];
			@SuppressWarnings("unchecked")
			V value = (V) keysAndValues[i + 1];
			table.put(key, value);
		}
		return Collections.unmodifiableMap(table);
	}

}
