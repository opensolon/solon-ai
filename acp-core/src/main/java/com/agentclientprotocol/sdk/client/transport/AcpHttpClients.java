/*
 * Copyright 2025-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.client.transport;

import java.util.Iterator;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves the HTTP and WebSocket clients the transports use by default. Both are looked up as
 * services, so {@code acp-core} needs neither {@code java.net.http} (Java 11) nor any other
 * networking library: on a Java 8 classpath the HTTP client is
 * {@link #httpUrlConnection()} (HTTP/1.1), and the WebSocket transport refuses to connect until a
 * connector is on the classpath.
 *
 * <p>Add {@code com.agentclientprotocol:acp-http-client-jdk} to the classpath to get the JDK's
 * own clients: HTTP/2 with the cleartext {@code h2c} probe the RFD asks for, and WebSocket.
 *
 * @author Mark Pollack
 */
public final class AcpHttpClients {

	private static final Logger logger = LoggerFactory.getLogger(AcpHttpClients.class);

	/**
	 * The HTTP client implementations on the classpath, by name: the key of the
	 * {@code META-INF/services/com.agentclientprotocol.sdk.client.transport.AcpHttpClientSupplier}
	 * file each module ships.
	 */
	private static final String HTTP_CLIENT_PROPERTY = "acp.httpClient";

	private AcpHttpClients() {
	}

	/**
	 * Returns the default HTTP client: the JDK-based one when {@code acp-http-client-jdk} is on the
	 * classpath, else one over {@link java.net.HttpURLConnection}, which speaks HTTP/1.1 only.
	 * @return a new client, which the transport that takes it closes
	 */
	public static AcpHttpClient defaultClient() {
		AcpHttpClient found = fromServices();
		if (found != null) {
			return found;
		}
		logger.debug("No AcpHttpClient service on the classpath; using HttpURLConnection (HTTP/1.1)");
		return httpUrlConnection();
	}

	/**
	 * Returns an HTTP client over {@link java.net.HttpURLConnection}: HTTP/1.1, no HTTP/2, and a
	 * response body that is read as it arrives for an event stream. It is what a Java 8 build gets
	 * when no {@code acp-http-client-jdk} is present.
	 * @return a new client
	 */
	public static AcpHttpClient httpUrlConnection() {
		return new HttpUrlConnectionAcpHttpClient();
	}

	/**
	 * Returns the client supplier a module on the classpath registers, or null when none does.
	 * The {@code acp.httpClient} system property picks one by name when several do.
	 * @return the supplier, or null
	 */
	static @Nullable AcpHttpClientSupplier supplier() {
		String wanted = System.getProperty(HTTP_CLIENT_PROPERTY);
		Iterator<AcpHttpClientSupplier> found = ServiceLoader.load(AcpHttpClientSupplier.class).iterator();
		while (found.hasNext()) {
			AcpHttpClientSupplier supplier = found.next();
			if (wanted == null || wanted.equals(supplier.name())) {
				return supplier;
			}
		}
		return null;
	}

	private static @Nullable AcpHttpClient fromServices() {
		try {
			AcpHttpClientSupplier supplier = supplier();
			return (supplier != null) ? supplier.httpClient() : null;
		}
		catch (ServiceConfigurationError e) {
			logger.warn("An AcpHttpClient service could not be loaded; using HttpURLConnection", e);
			return null;
		}
	}

}
