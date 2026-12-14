/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.identity;

import com.agentclientprotocol.sdk.util.Assert;
import org.jspecify.annotations.Nullable;
import java.util.Objects;

/**
 * An answer together with the user who gave it. An agent asks for one when the person who answers
 * may not be the person whose turn asked, as when a supervisor approves a tool call during an
 * adjuster's prompt: {@code context.client().requestPermissionAttributed(request)} emits the
 * client's answer with the identity the client carried beside it (in process, the identity of the
 * application request that completed the answer, see {@code AcpReply}), while
 * {@code context.getIdentity()} stays the turn's.
 */
public final class Attributed<T> {
	private final T value;
	private final @Nullable AcpIdentity identity;
	/**
	 * Creates an attributed answer.
	 * @param value the answer; not null
	 * @param identity who answered, or null
	 * @throws IllegalArgumentException if {@code value} is null
	 */
	public Attributed(T value,
			@Nullable AcpIdentity identity) {
		Assert.notNull(value, "The value must not be null");
		this.value = value;
		this.identity = identity;
	}
	public T value() { return value; }
	public @Nullable AcpIdentity identity() { return identity; }

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (o == null || getClass() != o.getClass()) {
			return false;
		}
		Attributed<T> that = (Attributed<T>) o;
		return Objects.equals(this.value, that.value)
				&& Objects.equals(this.identity, that.identity);
	}

	@Override
	public int hashCode() {
		int result = 1;
		result = 31 * result + Objects.hashCode(this.value);
		result = 31 * result + Objects.hashCode(this.identity);
		return result;
	}

	@Override
	public String toString() {
		return "Attributed[value=" + this.value
			+ ", identity=" + this.identity
			+ "]";
	}
}
