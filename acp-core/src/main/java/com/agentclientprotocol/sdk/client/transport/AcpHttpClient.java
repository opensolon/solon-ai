/*
 * Copyright 2025-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.client.transport;

import java.net.URI;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;
import java.io.InputStream;

/**
 * The HTTP client a Streamable HTTP connection sends its requests through. The SDK's own
 * transports take one of these rather than a {@code java.net.http.HttpClient}, which is Java 11:
 * a Java 8 build gets {@link AcpHttpClients#httpUrlConnection()} (HTTP/1.1), and a build that also
 * has {@code acp-http-client-jdk} gets {@link AcpHttpClients#defaultClient()}, which speaks HTTP/2
 * and can probe cleartext {@code h2c} as the RFD asks.
 *
 * <p>An implementation delivers {@link #send} results on the calling thread's scheduler unless it
 * says otherwise; the transport moves them onto its own executor.
 *
 * @author Mark Pollack
 * @see AcpHttpClients
 */
public interface AcpHttpClient {

	/**
	 * Sends {@code request} and answers with the response head and a body stream. Subscribing
	 * starts the exchange; cancelling the subscription aborts it.
	 * @param request the request, built by the transport
	 * @return a {@code Mono} of the response, once its head has been read
	 */
	Mono<AcpHttpResponse> send(AcpHttpRequest request);

	/**
	 * Returns whether this client can speak HTTP/2, which decides whether the transport probes
	 * cleartext {@code h2c} before its first request.
	 * @return true when HTTP/2 is available
	 */
	boolean supportsHttp2();

	/**
	 * Releases the client's own resources, if it has any. A client the application supplied is
	 * still closed: it was given to one transport only.
	 */
	default void close() {
	}

	/**
	 * One request: the method, the URI, the headers and an optional body.
	 */
	final class AcpHttpRequest {

		private final URI uri;

		private final String method;

		private final Map<String, String> headers;

		private final byte[] body;

		private final boolean acceptEventStream;

		/**
		 * Creates a request.
		 * @param uri the request URI
		 * @param method the HTTP method, such as {@code POST}
		 * @param headers the request headers, by name
		 * @param body the body, empty for none
		 * @param acceptEventStream whether the response is expected to be a {@code text/event-stream}
		 * the caller reads as it arrives
		 */
		public AcpHttpRequest(URI uri, String method, Map<String, String> headers, byte[] body,
				boolean acceptEventStream) {
			this.uri = uri;
			this.method = method;
			this.headers = headers;
			this.body = body;
			this.acceptEventStream = acceptEventStream;
		}

		/**
		 * Returns the request URI.
		 * @return the URI
		 */
		public URI uri() {
			return uri;
		}

		/**
		 * Returns the HTTP method.
		 * @return the method, in upper case
		 */
		public String method() {
			return method;
		}

		/**
		 * Returns the request headers.
		 * @return the headers, by name
		 */
		public Map<String, String> headers() {
			return headers;
		}

		/**
		 * Returns the body.
		 * @return the body, empty for none
		 */
		public byte[] body() {
			return body;
		}

		/**
		 * Returns whether the response is an event stream the caller reads as it arrives, so the
		 * client must not buffer it.
		 * @return true for an SSE request
		 */
		public boolean acceptEventStream() {
			return acceptEventStream;
		}

	}

	/**
	 * One response: the status, the headers read so far and the body.
	 */
	interface AcpHttpResponse {

		/**
		 * Returns the response status.
		 * @return the status code
		 */
		int status();

		/**
		 * Returns the first value of a response header, compared without regard to case.
		 * @param name the header name, such as {@code Content-Type}
		 * @return the value, or null when the response has no such header
		 */
		@Nullable String header(String name);

		/**
		 * Returns the protocol the exchange ran on.
		 * @return {@code "HTTP/2"} or {@code "HTTP/1.1"}
		 */
		String protocol();

		/**
		 * Returns the body, which the caller closes. For an event stream it reads as frames
		 * arrive; otherwise the whole body is available.
		 * @return the body stream
		 */
		InputStream body();

	}

}
