/*
 * Copyright 2025-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.client.transport;

/**
 * A module that provides the JDK's (or any other) HTTP and WebSocket clients, registered as a
 * service so {@code acp-core} can find it without depending on it:
 * {@code META-INF/services/com.agentclientprotocol.sdk.client.transport.AcpHttpClientSupplier}.
 *
 * <p>{@code com.agentclientprotocol:acp-http-client-jdk} provides one, on Java 11 and later.
 *
 * @author Mark Pollack
 * @see AcpHttpClients#defaultClient()
 */
public interface AcpHttpClientSupplier {

	/**
	 * Returns this provider's name, for {@code -Dacp.httpClient=<name>} when several are on the
	 * classpath.
	 * @return the name, such as {@code "jdk"}
	 */
	String name();

	/**
	 * Returns a new HTTP client.
	 * @return the client
	 */
	AcpHttpClient httpClient();

	/**
	 * Returns a new WebSocket connector.
	 * @return the connector
	 */
	AcpWebSocketConnector webSocketConnector();

}
