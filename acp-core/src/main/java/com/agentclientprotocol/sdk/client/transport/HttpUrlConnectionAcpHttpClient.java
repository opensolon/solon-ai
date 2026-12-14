/*
 * Copyright 2025-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.client.transport;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLConnection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import com.agentclientprotocol.sdk.error.AcpConnectionException;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;

/**
 * The {@link AcpHttpClient} over {@link HttpURLConnection}, the HTTP client Java 8 has. It speaks
 * HTTP/1.1 only, so the transport skips its cleartext {@code h2c} probe; everything else the
 * Streamable HTTP profile needs is here, including a response body that a streaming request reads
 * as it arrives.
 *
 * <p>Each exchange runs on a daemon thread of its own, because {@code HttpURLConnection}
 * blocks; the transport moves the result onto its own executor. Cancelling the subscription
 * interrupts that thread, which closes an abandoned SSE stream.
 *
 * <p>Internal to the SDK; take {@link AcpHttpClients#httpUrlConnection()}.
 */
final class HttpUrlConnectionAcpHttpClient implements AcpHttpClient {

	/** No limit: an event stream stays open as long as the server keeps it open. */
	private static final int NO_TIMEOUT = 0;

	/** The connect timeout for a request whose response is awaited, as the JDK client's default. */
	private static final int CONNECT_TIMEOUT_MILLIS = (int) java.time.Duration.ofSeconds(10).toMillis();

	@Override
	public Mono<AcpHttpResponse> send(AcpHttpRequest request) {
		// One daemon thread per exchange, made here and gone when the exchange ends: the SDK's
		// transports own their threads (see SchedulerBestPracticesTest), and HttpURLConnection
		// blocks, so the call cannot run on the caller's.
		return Mono.create(sink -> {
			Thread worker = new Thread(() -> {
				try {
					sink.success(exchange(request));
				}
				catch (Throwable e) {
					sink.error(e);
				}
			}, "acp-http-url-connection");
			worker.setDaemon(true);
			sink.onCancel(worker::interrupt);
			worker.start();
		});
	}

	@Override
	public boolean supportsHttp2() {
		return false;
	}

	private AcpHttpResponse exchange(AcpHttpRequest request) throws IOException {
		HttpURLConnection connection = open(request);
		try {
			int status = connection.getResponseCode();
			if (status < 0) {
				throw new AcpConnectionException(
						"The server answered " + request.method() + " " + request.uri() + " without a status");
			}
			String protocol = (connection.getHeaderField(null) != null
					&& connection.getHeaderField(null).toUpperCase(Locale.ROOT).startsWith("HTTP/1.0")) ? "HTTP/1.0"
							: "HTTP/1.1";
			Map<String, String> headers = headersOf(connection);
			InputStream body = bodyOf(connection, status, request.acceptEventStream());
			return new Response(status, headers, protocol, body, connection);
		}
		catch (IOException | RuntimeException e) {
			connection.disconnect();
			throw e;
		}
	}

	private HttpURLConnection open(AcpHttpRequest request) throws IOException {
		URLConnection opened = request.uri().toURL().openConnection();
		if (!(opened instanceof HttpURLConnection)) {
			throw new AcpConnectionException("Not an HTTP URI: " + request.uri());
		}
		HttpURLConnection connection = (HttpURLConnection) opened;
		connection.setRequestMethod(request.method());
		connection.setConnectTimeout(CONNECT_TIMEOUT_MILLIS);
		// A streamed response is read until the server ends it; a buffered one arrives whole.
		connection.setReadTimeout(request.acceptEventStream() ? NO_TIMEOUT : CONNECT_TIMEOUT_MILLIS);
		connection.setInstanceFollowRedirects(false);
		// HttpURLConnection sends no Accept-Encoding of its own; asking for none keeps the body as
		// the server wrote it, which the SSE parser reads line by line.
		connection.setRequestProperty("Accept-Encoding", "identity");
		for (Map.Entry<String, String> header : request.headers().entrySet()) {
			connection.setRequestProperty(header.getKey(), header.getValue());
		}
		byte[] body = request.body();
		if (body.length > 0) {
			connection.setDoOutput(true);
			connection.setFixedLengthStreamingMode(body.length);
			try (OutputStream out = connection.getOutputStream()) {
				out.write(body);
			}
		}
		return connection;
	}

	/** The response headers, by name, with a repeated name's values joined as the wire has them. */
	private static Map<String, String> headersOf(HttpURLConnection connection) {
		Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
		for (Map.Entry<String, List<String>> header : connection.getHeaderFields().entrySet()) {
			if (header.getKey() == null) {
				continue;
			}
			headers.put(header.getKey(), String.join(",", header.getValue()));
		}
		return headers;
	}

	/**
	 * The body to hand the caller: the error stream for a failed status, the response's own stream
	 * otherwise. For a request that is not a stream, the body is buffered and the connection
	 * released, so a caller that forgets to close it leaks nothing.
	 */
	private static InputStream bodyOf(HttpURLConnection connection, int status, boolean eventStream)
			throws IOException {
		if (status >= 400) {
			InputStream error = connection.getErrorStream();
			return (error != null) ? new DisconnectingInputStream(error, connection)
					: new ByteArrayInputStream(new byte[0]);
		}
		InputStream body = connection.getInputStream();
		return eventStream ? new DisconnectingInputStream(body, connection) : body;
	}

	/** Closes the stream's connection when the caller closes the stream, as the JDK client does. */
	private static final class DisconnectingInputStream extends FilterInputStream {

		private final HttpURLConnection connection;

		private DisconnectingInputStream(InputStream in, HttpURLConnection connection) {
			super(in);
			this.connection = connection;
		}

		@Override
		public void close() throws IOException {
			try {
				super.close();
			}
			finally {
				connection.disconnect();
			}
		}

	}

	/** A response whose headers are already read and whose body is the connection's stream. */
	private static final class Response implements AcpHttpResponse {

		private final int status;

		private final Map<String, String> headers;

		private final String protocol;

		private final InputStream body;

		private final HttpURLConnection connection;

		private Response(int status, Map<String, String> headers, String protocol, InputStream body,
				HttpURLConnection connection) {
			this.status = status;
			this.headers = headers;
			this.protocol = protocol;
			this.body = body;
			this.connection = connection;
		}

		@Override
		public int status() {
			return status;
		}

		@Override
		public @Nullable String header(String name) {
			return headers.get(name);
		}

		@Override
		public String protocol() {
			return protocol;
		}

		@Override
		public InputStream body() {
			return body;
		}

	}

}
