/*
 * Copyright 2024-2024 the original author or authors.
 */

package io.modelcontextprotocol.util;

import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Miscellaneous utility methods.
 *
 * @author Christian Tzolov
 */

public final class Utils {

	/**
	 * Check whether the given {@code String} contains actual <em>text</em>.
	 * <p>
	 * More specifically, this method returns {@code true} if the {@code String} is not
	 * {@code null}, its length is greater than 0, and it contains at least one
	 * non-whitespace character.
	 * @param str the {@code String} to check (may be {@code null})
	 * @return {@code true} if the {@code String} is not {@code null}, its length is
	 * greater than 0, and it does not contain whitespace only
	 * @see Character#isWhitespace
	 */
	public static boolean hasText(@Nullable String str) {
		return (str != null && !isBlank(str));
	}

	/**
	 * Check whether the given {@code String} is blank, i.e. consists of whitespace only
	 * or is {@code null}.
	 * <p>
	 * This method is a Java 8 compatible replacement for {@code String.isBlank()} and
	 * preserves its Unicode whitespace semantics (see {@link Character#isWhitespace}).
	 * @param str the {@code String} to check (may be {@code null})
	 * @return {@code true} if the {@code String} is {@code null} or contains whitespace
	 * only
	 * @see Character#isWhitespace
	 */
	public static boolean isBlank(@Nullable String str) {
		if (str == null) {
			return true;
		}
		for (int i = 0; i < str.length(); i++) {
			if (!Character.isWhitespace(str.charAt(i))) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Atomically sets the value of the given reference to {@code update} if and only if
	 * the current value {@code == expected}, returning the value observed at the
	 * linearization point.
	 * <p>
	 * This is a Java 8 compatible replacement for
	 * {@code AtomicReference.compareAndExchange(expected, update)}. The comparison uses
	 * reference identity (never {@code equals}) and the returned value is the old value
	 * observed at the moment the operation linearized, exactly like the JDK 9+ API.
	 * @param reference the atomic reference to update (must not be {@code null})
	 * @param expected the expected current value (compared by identity)
	 * @param update the new value to set when the expectation holds
	 * @return the value observed when the operation linearized: {@code expected} when the
	 * exchange succeeded, otherwise the current (unchanged) value
	 * @param <T> the type of the referenced value
	 */
	public static <T> T compareAndExchange(AtomicReference<T> reference, T expected, T update) {
		for (;;) {
			T current = reference.get();
			if (current != expected) {
				return current;
			}
			if (reference.compareAndSet(expected, update)) {
				return expected;
			}
		}
	}

	/**
	 * Returns an unmodifiable snapshot of the given list.
	 * <p>
	 * This is a Java 8 compatible replacement for {@code List.copyOf(list)}: the result is
	 * a copy (later changes to {@code list} are not visible), keeps the iteration order,
	 * cannot be modified, and {@code null} elements are rejected with a
	 * {@link NullPointerException}. Unlike {@code List.copyOf}, the returned list is
	 * always a new instance.
	 * @param list the list to copy (must not be {@code null})
	 * @return an unmodifiable copy of {@code list}
	 * @param <E> the element type
	 * @throws NullPointerException if {@code list} or any of its elements is
	 * {@code null}
	 */
	public static <E> List<E> immutableCopy(Collection<? extends E> list) {
		Objects.requireNonNull(list, "list");
		if (list.isEmpty()) {
			return Collections.emptyList();
		}
		List<E> copy = new ArrayList<>(list.size());
		for (E element : list) {
			copy.add(Objects.requireNonNull(element, "element"));
		}
		return Collections.unmodifiableList(copy);
	}

	/**
	 * Returns an unmodifiable snapshot of the given set.
	 * <p>
	 * This is a Java 8 compatible replacement for {@code Set.copyOf(set)}: the result is
	 * a copy, cannot be modified, and {@code null} elements are rejected with a
	 * {@link NullPointerException}. The iteration order of {@code set} is kept (a
	 * guarantee {@code Set.copyOf} does not give).
	 * @param set the set to copy (must not be {@code null})
	 * @return an unmodifiable copy of {@code set}
	 * @param <E> the element type
	 * @throws NullPointerException if {@code set} or any of its elements is {@code null}
	 */
	public static <E> Set<E> immutableSetCopy(Collection<? extends E> set) {
		Objects.requireNonNull(set, "set");
		if (set.isEmpty()) {
			return Collections.emptySet();
		}
		Set<E> copy = new LinkedHashSet<>();
		for (E element : set) {
			copy.add(Objects.requireNonNull(element, "element"));
		}
		return Collections.unmodifiableSet(copy);
	}

	/**
	 * Returns an unmodifiable snapshot of the given map.
	 * <p>
	 * This is a Java 8 compatible replacement for {@code Map.copyOf(map)}: the result is
	 * a copy, cannot be modified, and {@code null} keys or values are rejected with a
	 * {@link NullPointerException}. The iteration order of {@code map} is kept (a
	 * guarantee {@code Map.copyOf} does not give).
	 * @param map the map to copy (must not be {@code null})
	 * @return an unmodifiable copy of {@code map}
	 * @param <K> the key type
	 * @param <V> the value type
	 * @throws NullPointerException if {@code map} or any of its keys or values is
	 * {@code null}
	 */
	public static <K, V> Map<K, V> immutableCopy(Map<? extends K, ? extends V> map) {
		Objects.requireNonNull(map, "map");
		if (map.isEmpty()) {
			return Collections.emptyMap();
		}
		Map<K, V> copy = new LinkedHashMap<>();
		for (Map.Entry<? extends K, ? extends V> entry : map.entrySet()) {
			copy.put(Objects.requireNonNull(entry.getKey(), "key"), Objects.requireNonNull(entry.getValue(), "value"));
		}
		return Collections.unmodifiableMap(copy);
	}

	/**
	 * Returns {@code obj} if it is non-{@code null}, otherwise {@code defaultObj}.
	 * <p>
	 * This is a Java 8 compatible replacement for
	 * {@code Objects.requireNonNullElse(obj, defaultObj)}.
	 * @param obj an object
	 * @param defaultObj the object to return if {@code obj} is {@code null}
	 * @return {@code obj} if non-{@code null}, otherwise {@code defaultObj}
	 * @param <T> the type of the reference
	 * @throws NullPointerException if both {@code obj} and {@code defaultObj} are
	 * {@code null}
	 */
	public static <T> T requireNonNullElse(@Nullable T obj, T defaultObj) {
		return (obj != null) ? obj : Objects.requireNonNull(defaultObj, "defaultObj");
	}

	/**
	 * Return {@code true} if the supplied Collection is {@code null} or empty. Otherwise,
	 * return {@code false}.
	 * @param collection the Collection to check
	 * @return whether the given Collection is empty
	 */
	public static boolean isEmpty(@Nullable Collection<?> collection) {
		return (collection == null || collection.isEmpty());
	}

	/**
	 * Return {@code true} if the supplied Map is {@code null} or empty. Otherwise, return
	 * {@code false}.
	 * @param map the Map to check
	 * @return whether the given Map is empty
	 */
	public static boolean isEmpty(@Nullable Map<?, ?> map) {
		return (map == null || map.isEmpty());
	}

	/**
	 * Resolves the given endpoint URL against the base URL.
	 * <ul>
	 * <li>If the endpoint URL is relative, it will be resolved against the base URL.</li>
	 * <li>If the endpoint URL is absolute, it will be validated to ensure it matches the
	 * base URL's scheme, authority, and path prefix.</li>
	 * <li>If validation fails for an absolute URL, an {@link IllegalArgumentException} is
	 * thrown.</li>
	 * </ul>
	 * @param baseUrl The base URL (must be absolute)
	 * @param endpointUrl The endpoint URL (can be relative or absolute)
	 * @return The resolved endpoint URI
	 * @throws IllegalArgumentException If the absolute endpoint URL does not match the
	 * base URL or URI is malformed
	 */
	public static URI resolveUri(URI baseUrl, String endpointUrl) {
		if (!Utils.hasText(endpointUrl)) {
			return baseUrl;
		}
		URI endpointUri = URI.create(endpointUrl);
		if (endpointUri.isAbsolute() && !isUnderBaseUri(baseUrl, endpointUri)) {
			throw new IllegalArgumentException("Absolute endpoint URL does not match the base URL.");
		}
		else {
			return baseUrl.resolve(endpointUri);
		}
	}

	/**
	 * Checks if the given absolute endpoint URI falls under the base URI. It validates
	 * the scheme, authority (host and port), and ensures that the base path is a prefix
	 * of the endpoint path.
	 * @param baseUri The base URI
	 * @param endpointUri The endpoint URI to check
	 * @return true if endpointUri is within baseUri's hierarchy, false otherwise
	 */
	private static boolean isUnderBaseUri(URI baseUri, URI endpointUri) {
		if (!baseUri.getScheme().equals(endpointUri.getScheme())
				|| !baseUri.getAuthority().equals(endpointUri.getAuthority())) {
			return false;
		}

		URI normalizedBase = baseUri.normalize();
		URI normalizedEndpoint = endpointUri.normalize();

		String basePath = normalizedBase.getPath();
		String endpointPath = normalizedEndpoint.getPath();

		if (basePath.endsWith("/")) {
			basePath = basePath.substring(0, basePath.length() - 1);
		}
		return endpointPath.startsWith(basePath);
	}

}
