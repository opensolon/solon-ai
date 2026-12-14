/*
 * Copyright 2025-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.client.transport;

import com.agentclientprotocol.sdk.util.Strings;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

import com.agentclientprotocol.sdk.error.AcpConnectionException;
import com.agentclientprotocol.sdk.json.AcpJsonMapper;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.agentclientprotocol.sdk.spec.AcpSchema.JSONRPCMessage;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * One open Server-Sent Events stream of a Streamable HTTP client: reads its events on a
 * thread of the transport's executor, held while the stream is open, turns each into a JSON-RPC message, and hands it to the
 * {@link Listener}. Reconnecting is the listener's business; the stream only reports that
 * it ended without being closed.
 */
final class SseStream {

	private static final Logger logger = LoggerFactory.getLogger(SseStream.class);

	/** Receives what a stream reads, and its unexpected end. */
	interface Listener {

		/** Delivers a message read from the stream of {@code scope}. */
		Mono<Void> onMessage(RouteScope scope, JSONRPCMessage message);

		/**
		 * An event that is not a JSON-RPC message was skipped.
		 * @param scope the stream it came on
		 * @param error why it could not be read
		 * @param data the event's data
		 */
		void onUnreadable(RouteScope scope, Throwable error, String data);

		/** The stream ended, or failed, without having been closed. */
		void onUnexpectedClose(SseStream stream, Throwable error);

		/** Whether the transport is closing, which makes the end of a stream expected. */
		boolean transportClosing();

	}

	private final RouteScope scope;

	private final InputStream body;

	private final AcpJsonMapper jsonMapper;

	private final Listener listener;

	private final AtomicBoolean closed = new AtomicBoolean(false);

	private volatile @Nullable Future<?> readerTask;

	/** Whether this stream carried at least one event; resets the reconnect budget. */
	private volatile boolean delivered;

	/** Reconnects in a row, ending with this stream, that delivered nothing. */
	private volatile int barrenReconnects;

	SseStream(RouteScope scope, InputStream body, AcpJsonMapper jsonMapper, Listener listener) {
		this.scope = scope;
		this.body = body;
		this.jsonMapper = jsonMapper;
		this.listener = listener;
	}

	RouteScope scope() {
		return scope;
	}

	boolean isClosed() {
		return closed.get();
	}

	boolean delivered() {
		return delivered;
	}

	int barrenReconnects() {
		return barrenReconnects;
	}

	void barrenReconnects(int barrenReconnects) {
		this.barrenReconnects = barrenReconnects;
	}

	/**
	 * Starts reading on a thread of {@code executor}, holding one of {@code permits} until the
	 * read ends: the permits bound the number of open streams.
	 * @throws AcpConnectionException when no permit is left, or the executor refuses the
	 * reader; the stream is closed
	 */
	void start(Executor executor, Semaphore permits, int maxStreams) {
		if (!permits.tryAcquire()) {
			close();
			throw new AcpConnectionException("Maximum active SSE streams exceeded: " + maxStreams);
		}
		FutureTask<Void> task = new FutureTask<>(this::readLoop, null);
		this.readerTask = task;
		try {
			// The permit is released outside the FutureTask: a reader cancelled before it
			// runs never enters readLoop, but still returns its permit.
			executor.execute(() -> {
				try {
					task.run();
				}
				finally {
					permits.release();
				}
			});
		}
		catch (RejectedExecutionException e) {
			permits.release();
			close();
			throw new AcpConnectionException("Maximum active SSE streams exceeded: " + maxStreams, e);
		}
	}

	void close() {
		if (closed.compareAndSet(false, true)) {
			try {
				body.close();
			}
			catch (IOException ignored) {
				// Best effort: the stream is abandoned either way, and cancelling the
				// reader below stops the read loop.
			}
			Future<?> task = this.readerTask;
			if (task != null) {
				task.cancel(true);
			}
		}
	}

	private void readLoop() {
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
			readEvents(reader);
			if (!closed.get() && !listener.transportClosing()) {
				throw new AcpConnectionException("SSE stream closed unexpectedly: " + scope);
			}
		}
		catch (Exception e) {
			if (!closed.get()) {
				listener.onUnexpectedClose(this, e);
			}
		}
	}

	/**
	 * Reads events until the stream ends or is closed. An event is the {@code data:} lines
	 * up to a blank line; comment lines ({@code :}) and other fields are ignored.
	 */
	private void readEvents(BufferedReader reader) throws IOException {
		StringBuilder dataBuffer = new StringBuilder();
		String line;
		while (!closed.get() && (line = reader.readLine()) != null) {
			if (line.isEmpty()) {
				dispatchEvent(dataBuffer);
				dataBuffer.setLength(0);
			}
			else if (line.startsWith("data:")) {
				if (dataBuffer.length() > 0) {
					dataBuffer.append('\n');
				}
				dataBuffer.append(Strings.stripLeading(line.substring(5)));
			}
		}
		dispatchEvent(dataBuffer);
	}

	private void dispatchEvent(StringBuilder dataBuffer) {
		if (dataBuffer.length() == 0) {
			return;
		}
		try {
			JSONRPCMessage message = AcpSchema.deserializeJsonRpcMessage(jsonMapper, dataBuffer.toString());
			delivered = true;
			listener.onMessage(scope, message).subscribe(v -> {
			}, error -> {
				if (isLive()) {
					logger.warn("Failed to process SSE event from {}", scope, error);
				}
			});
		}
		catch (Exception e) {
			if (isLive()) {
				logger.warn("Skipped an SSE event from {} that is not a JSON-RPC message", scope, e);
				listener.onUnreadable(scope, e, dataBuffer.toString());
			}
		}
	}

	private boolean isLive() {
		return !closed.get() && !listener.transportClosing();
	}

}
