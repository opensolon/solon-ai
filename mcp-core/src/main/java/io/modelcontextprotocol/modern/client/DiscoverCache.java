/*
 * Copyright 2026-2026 the original author or authors.
 */

package io.modelcontextprotocol.modern.client;

import io.modelcontextprotocol.modern.McpSchema.DiscoverResult;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The last {@code server/discover} result of a client, kept for its {@code ttlMs}.
 * Concurrent calls that find nothing fresh may each ask the server. Thread-safe.
 */
final class DiscoverCache {

	private final AtomicReference<Kept> kept = new AtomicReference<>();

	/**
	 * The kept result, or {@code null} if there is none or its {@code ttlMs} has passed.
	 */
	@Nullable DiscoverResult fresh() {
		Kept current = this.kept.get();
		return current != null && System.nanoTime() - current.expiresAtNanos < 0 ? current.result : null;
	}

	/**
	 * Keeps {@code result} if its {@code ttlMs} allows it.
	 */
	DiscoverResult keep(DiscoverResult result) {
		if (result.ttlMs() > 0) {
			this.kept.set(new Kept(result, Deadlines.after(Duration.ofMillis(result.ttlMs()))));
		}
		return result;
	}

	private static final class Kept {

		private final DiscoverResult result;

		private final long expiresAtNanos;

		Kept(DiscoverResult result, long expiresAtNanos) {
			this.result = result;
			this.expiresAtNanos = expiresAtNanos;
		}

		DiscoverResult result() {
			return this.result;
		}

		long expiresAtNanos() {
			return this.expiresAtNanos;
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (!(o instanceof Kept)) {
				return false;
			}
			Kept that = (Kept) o;
			return Objects.equals(this.result, that.result) && this.expiresAtNanos == that.expiresAtNanos;
		}

		@Override
		public int hashCode() {
			return Objects.hash(this.result, this.expiresAtNanos);
		}

		@Override
		public String toString() {
			return "Kept[result=" + this.result + ", expiresAtNanos=" + this.expiresAtNanos + "]";
		}

	}

}
