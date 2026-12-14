/*
 * Copyright 2025-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.client.transport;

import java.net.URI;
import java.time.Duration;

import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;

/**
 * Opens the WebSocket a {@link WebSocketAcpClientTransport} talks through, one ACP message per
 * text frame. Java 8 has no WebSocket client, so the transport gets one from a
 * module on the classpath: {@code com.agentclientprotocol:acp-http-client-jdk} provides the JDK's
 * own on Java 11 and later. Without it the transport still builds, and {@code connect} fails with
 * an {@link IllegalStateException} naming the module to add.
 *
 * @author Mark Pollack
 */
public interface AcpWebSocketConnector {

	/**
	 * Opens a connection to {@code uri}.
	 * @param uri the endpoint: a {@code ws} or {@code wss} URI including its path
	 * @param listener the events of the connection
	 * @param connectTimeout how long the handshake may take
	 * @return a {@code Mono} of the open connection, completing once the handshake is done
	 */
	Mono<AcpWebSocket> connect(URI uri, AcpWebSocketListener listener, Duration connectTimeout);

	/**
	 * The SDK's side of one WebSocket connection: sends frames and closes.
	 */
	interface AcpWebSocket {

		/**
		 * Sends {@code text} as one complete text frame, waiting until it is sent.
		 * @param text the frame
		 * @param last whether this frame ends the message; always true for ACP
		 * @return a {@code Mono} completing once the frame is sent
		 */
		Mono<Void> sendText(String text, boolean last);

		/**
		 * Closes the connection with a normal closure, code 1000.
		 * @return a {@code Mono} completing once the close is sent
		 */
		Mono<Void> close();

		/**
		 * Closes the connection and drops any frame still queued, as the transport does when it
		 * is closed rather than closed gracefully.
		 */
		void abort();

	}

	/**
	 * The connection's events, called on the connector's I/O thread: no handler may block.
	 */
	interface AcpWebSocketListener {

		/**
		 * The connection is open.
		 */
		void onOpen();

		/**
		 * A text frame arrived, whole or as the last part of a fragmented message.
		 * @param text the frame
		 * @param last whether the message continues
		 */
		void onText(CharSequence text, boolean last);

		/**
		 * The connection closed.
		 * @param statusCode the close code, or 1006 when it dropped without one
		 * @param reason the close reason, if any
		 */
		void onClose(int statusCode, @Nullable String reason);

		/**
		 * The connection failed.
		 * @param error the failure
		 */
		void onError(Throwable error);

	}

}
