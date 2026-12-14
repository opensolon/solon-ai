/*
 * Copyright 2025-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.client.transport;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import com.agentclientprotocol.sdk.client.transport.AcpHttpClient.AcpHttpRequest;
import com.agentclientprotocol.sdk.client.transport.AcpHttpClient.AcpHttpResponse;
import com.agentclientprotocol.sdk.error.AcpConnectionException;
import com.agentclientprotocol.sdk.util.AcpSchedulers;
import com.agentclientprotocol.sdk.util.Strings;
import com.agentclientprotocol.sdk.util.VirtualThreads;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

/**
 * The HTTP exchanges of a Streamable HTTP client connection: the scope headers, the HTTP
 * version settled by the cleartext probe, and the POST, GET and DELETE requests with the
 * status and content type each must answer with. Completion signals are delivered on the
 * transport's work executor (the application's, or virtual threads on JDK 21 and later), else
 * on a bounded executor of their own rather than the HTTP client's.
 */
final class StreamableHttpRequests {

	private static final Logger logger = LoggerFactory.getLogger(StreamableHttpRequests.class);

	static final String HEADER_CONNECTION_ID = "Acp-Connection-Id";

	static final String HEADER_SESSION_ID = "Acp-Session-Id";

	static final String CONTENT_TYPE_JSON = "application/json";

	static final String CONTENT_TYPE_EVENT_STREAM = "text/event-stream";

	static final Duration PROBE_TIMEOUT = Duration.ofSeconds(5);

	/**
	 * An HTTP client, the executor the transport's own work runs on, and the executor this
	 * transport created and so shuts down, if any.
	 */
	static final class HttpClientBundle {
		private final AcpHttpClient httpClient;
		private final @Nullable ExecutorService ownedExecutor;
		private final @Nullable Executor workExecutor;
		/**
		 * @param httpClient the client the requests are sent with
		 * @param ownedExecutor the executor the transport created, shut down when it closes
		 * @param workExecutor what hands over HTTP results and reads the SSE streams: the
		 * application's executor, or a virtual-thread executor of the transport's own; null for
		 * the transport's bounded platform pools (JDK 17)
		 */
		public HttpClientBundle(AcpHttpClient httpClient,
				@Nullable ExecutorService ownedExecutor,
				@Nullable Executor workExecutor) {
			this.httpClient = httpClient;
			this.ownedExecutor = ownedExecutor;
			this.workExecutor = workExecutor;
		}
		public AcpHttpClient httpClient() { return httpClient; }
		public @Nullable ExecutorService ownedExecutor() { return ownedExecutor; }
		public @Nullable Executor workExecutor() { return workExecutor; }

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (o == null || getClass() != o.getClass()) {
				return false;
			}
			HttpClientBundle that = (HttpClientBundle) o;
			return Objects.equals(this.httpClient, that.httpClient)
					&& Objects.equals(this.ownedExecutor, that.ownedExecutor)
					&& Objects.equals(this.workExecutor, that.workExecutor);
		}

		@Override
		public int hashCode() {
			int result = 1;
			result = 31 * result + Objects.hashCode(this.httpClient);
			result = 31 * result + Objects.hashCode(this.ownedExecutor);
			result = 31 * result + Objects.hashCode(this.workExecutor);
			return result;
		}

		@Override
		public String toString() {
			return "HttpClientBundle[httpClient=" + this.httpClient
				+ ", ownedExecutor=" + this.ownedExecutor
				+ ", workExecutor=" + this.workExecutor
				+ "]";
		}
		/**
		 * The SPI's client (the JDK one from {@code acp-http-client-jdk} when it is on the
		 * classpath, else HTTP/1.1 over {@code HttpURLConnection}), with the options' executor;
		 * without one, a virtual thread per task on JDK 21 and later, else a bounded pool of
		 * daemon threads.
		 */
		static HttpClientBundle createDefault(StreamableHttpAcpClientTransportOptions options) {
			return of(AcpHttpClients.defaultClient(), options);
		}

		/**
		 * The application's client, with the transport's own work on the options' executor;
		 * without one, a virtual thread per task on JDK 21 and later, else bounded pools.
		 */
		static HttpClientBundle of(AcpHttpClient httpClient, StreamableHttpAcpClientTransportOptions options) {
			Executor supplied = options.executor();
			ExecutorService virtual = (supplied != null) ? null : ownVirtualExecutor(options);
			Executor work = (supplied != null) ? supplied : virtual;
			// With neither, the transport keeps a bounded pool for delivering HTTP results, and
			// leaves workExecutor null so the SSE streams get a pool of their own: sharing one
			// pool would let blocked stream reads starve the requests that feed them.
			ExecutorService owned = (work != null) ? virtual : boundedExecutor(options.httpWorkerThreads(),
					options.httpQueueCapacity(), "acp-streamable-http-client");
			return new HttpClientBundle(httpClient, owned, work);
		}

	
	}

	/** A virtual thread per task, unless the options say platform threads or the JDK has none. */
	private static @Nullable ExecutorService ownVirtualExecutor(StreamableHttpAcpClientTransportOptions options) {
		return options.virtualThreads() ? VirtualThreads.newPerTaskExecutor("acp-streamable-http") : null;
	}

	private final URI endpointUri;

	private final AcpHttpClient httpClient;

	private final @Nullable ExecutorService ownedHttpExecutor;

	/** Delivers the results of HTTP calls: the options' executor, or a bounded pool of our own. */
	private final Executor httpSignalExecutor;

	private final @Nullable ExecutorService ownedSignalExecutor;

	private volatile @Nullable String connectionId;


	StreamableHttpRequests(URI endpointUri, HttpClientBundle bundle, StreamableHttpAcpClientTransportOptions options) {
		this.endpointUri = endpointUri;
		this.httpClient = bundle.httpClient();
		this.ownedHttpExecutor = bundle.ownedExecutor();
		Executor work = bundle.workExecutor();
		this.ownedSignalExecutor = (work != null) ? null
				: boundedExecutor(options.httpSignalThreads(), options.httpQueueCapacity(), "acp-streamable-http-signal");
		this.httpSignalExecutor = (work != null) ? work : Objects.requireNonNull(this.ownedSignalExecutor);
	}

	static ExecutorService boundedExecutor(int threads, int queueCapacity, String threadName) {
		return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS,
				new ArrayBlockingQueue<>(queueCapacity), daemonThreadFactory(threadName),
				new ThreadPoolExecutor.AbortPolicy());
	}

	static ThreadFactory daemonThreadFactory(String threadName) {
		return runnable -> {
			Thread thread = new Thread(runnable, threadName);
			thread.setDaemon(true);
			return thread;
		};
	}

	@Nullable String connectionId() {
		return connectionId;
	}

	void connectionId(@Nullable String connectionId) {
		this.connectionId = connectionId;
	}

	/**
	 * The transport requires HTTP/2 where the client can negotiate it (RFD). Over
	 * cleartext {@code http} the h2c upgrade is honoured by servers only on a request without
	 * a body, and {@code initialize} is a POST: a bodiless GET first upgrades the connection.
	 * A client that speaks HTTP/1.1 only ({@link AcpHttpClient#supportsHttp2()} false, the
	 * Java 8 {@code HttpURLConnection} one) skips the probe. A GET rather than OPTIONS because
	 * some h2c servers (Hypercorn) upgrade a GET but answer OPTIONS with 405 on HTTP/1.1. It
	 * carries no connection id, so servers answer it with a 4xx without opening a stream.
	 */
	Mono<Void> upgradeCleartextToHttp2() {
		if (!"http".equalsIgnoreCase(endpointUri.getScheme()) || !httpClient.supportsHttp2()) {
			return Mono.empty();
		}
		AcpHttpRequest probe = new AcpHttpRequest(endpointUri, "GET", Collections.emptyMap(), EMPTY_BODY, false);
		// Cancelling the Mono on timeout cancels the HTTP exchange (see sendAsync).
		return sendAsync(probe)
			.timeout(PROBE_TIMEOUT, AcpSchedulers.timeouts())
			.doOnNext(response -> logger.debug("Cleartext probe to {} answered {}", endpointUri, response.protocol()))
			.then()
			.onErrorResume(error -> {
				logger.debug("Cleartext HTTP/2 probe to {} failed ({}); the client keeps its own version",
						endpointUri, error.getMessage());
				return Mono.empty();
			});
	}

	private static final byte[] EMPTY_BODY = new byte[0];

	/** A JSON POST of {@code json} in {@code scope}, not yet sent. */
	AcpHttpRequest jsonPost(RouteScope scope, String json) {
		Map<String, String> headers = new LinkedHashMap<>();
		headers.put("Content-Type", CONTENT_TYPE_JSON);
		headers.put("Accept", CONTENT_TYPE_JSON);
		addScopeHeaders(headers, scope);
		return request("POST", headers, json.getBytes(StandardCharsets.UTF_8), false);
	}

	/** Posts a message that the server must accept with 202. */
	Mono<Void> postAccepted(RouteScope scope, String json) {
		return sendAsync(jsonPost(scope, json)).flatMap(response -> expectStatus(response, 202, "for POST"));
	}

	/** Opens the SSE stream of {@code scope}; emits its body or an error, never completes empty. */
	Mono<InputStream> openEventStream(RouteScope scope) {
		Map<String, String> headers = new LinkedHashMap<>();
		headers.put("Accept", CONTENT_TYPE_EVENT_STREAM);
		addScopeHeaders(headers, scope);
		return sendAsync(request("GET", headers, EMPTY_BODY, true))
			.flatMap(response -> expectStatus(response, 200, "when opening SSE stream")
				.then(expectContentType(response, CONTENT_TYPE_EVENT_STREAM, "response"))
				.then(Mono.fromSupplier(response::body)));
	}

	/** Deletes the connection; the server must accept with 202. */
	Mono<Void> deleteConnection(String id) {
		Map<String, String> headers = new LinkedHashMap<>();
		headers.put(HEADER_CONNECTION_ID, id);
		return sendAsync(request("DELETE", headers, EMPTY_BODY, false))
			.flatMap(response -> expectStatus(response, 202, "for DELETE"));
	}

	private AcpHttpRequest request(String method, Map<String, String> headers, byte[] body, boolean eventStream) {
		return new AcpHttpRequest(endpointUri, method, Collections.unmodifiableMap(headers), body, eventStream);
	}

	static Mono<Void> expectStatus(AcpHttpResponse response, int status, String what) {
		if (response.status() != status) {
			return Mono.error(new AcpConnectionException(
					"Expected " + status + " " + what + ", got " + response.status()));
		}
		return Mono.empty();
	}

	static Mono<Void> expectContentType(AcpHttpResponse response, String expected, String what) {
		String contentType = response.header("Content-Type");
		if (contentType == null || !contentType.toLowerCase(Locale.ROOT).contains(expected)) {
			return Mono.error(new AcpConnectionException(
					"Expected " + expected + " " + what + ", got " + contentType));
		}
		return Mono.empty();
	}

	private void addScopeHeaders(Map<String, String> headers, RouteScope scope) {
		if (!scope.isBootstrap()) {
			headers.put(HEADER_CONNECTION_ID, requireConnectionId());
		}
		if (scope.isSession()) {
			headers.put(HEADER_SESSION_ID, scope.boundSessionId());
		}
	}

	private String requireConnectionId() {
		String currentConnectionId = this.connectionId;
		if (currentConnectionId == null || Strings.isBlank(currentConnectionId)) {
			throw new AcpConnectionException("Missing " + HEADER_CONNECTION_ID);
		}
		return currentConnectionId;
	}

	/**
	 * Sends {@code request} and delivers its answer on {@link #httpSignalExecutor}, so the
	 * caller's chain never runs on the client's own thread. The subscription is cancelled when
	 * the caller cancels, which is how an abandoned SSE stream is closed.
	 */
	Mono<AcpHttpResponse> sendAsync(AcpHttpRequest request) {
		return Mono.<AcpHttpResponse>create(sink -> {
			Disposable subscription = httpClient.send(request).subscribe(response -> {
				try {
					httpSignalExecutor.execute(() -> sink.success(response));
				}
				catch (RejectedExecutionException e) {
					sink.error(e);
				}
			}, sink::error);
			sink.onCancel(subscription::dispose);
		});
	}

	/** Releases the executors this transport owns; never the application's. */
	void shutdown() {
		connectionId = null;
		if (ownedSignalExecutor != null) {
			ownedSignalExecutor.shutdownNow();
		}
		if (ownedHttpExecutor != null) {
			ownedHttpExecutor.shutdownNow();
		}
	}

}
