/*
 * Copyright 2025-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.client.transport;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import com.agentclientprotocol.sdk.util.Strings;
import com.agentclientprotocol.sdk.error.AcpConnectionException;
import com.agentclientprotocol.sdk.json.AcpJsonMapper;
import com.agentclientprotocol.sdk.util.Tables;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.agentclientprotocol.sdk.spec.AcpSchema.JSONRPCMessage;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Routing state of a Streamable HTTP client connection: which HTTP scope each outbound
 * message is posted in, on which SSE stream the answer to each client request is
 * expected, and in which scope the client must answer each agent request.
 */
final class StreamableHttpRoutes {

	private static final Logger logger = LoggerFactory.getLogger(StreamableHttpRoutes.class);

	/** What a client request is, as far as routing its response goes. */
	enum RequestKind {

		INITIALIZE,

		SESSION_NEW,

		SESSION_LOAD,

		GENERIC

	}

	/** The HTTP scope a method is posted in, before its session id is known. */
	private enum MethodScope {

		/** {@code initialize}: no connection exists yet. */
		BOOTSTRAP,

		/** Posted with {@code Acp-Connection-Id} only, answered on the connection stream. */
		CONNECTION,

		/** Posted with {@code Acp-Session-Id} naming {@code params.sessionId}, answered on that session's stream. */
		SESSION,

		/**
		 * Posted like {@link #SESSION}, answered on the connection stream: the RFD's load
		 * family, which the client sends before it holds the session.
		 */
		SESSION_ANSWERED_ON_CONNECTION

	}

	/**
	 * Every client-to-agent method of ACP v1, stable and unstable (schema/v1/meta.json,
	 * meta.unstable.json), and the {@code $/} protocol methods. The transport RFD (Identity
	 * Model) asks for {@code Acp-Session-Id} on every session-scoped POST; a method is
	 * session-scoped when its params require a {@code sessionId}, as in the Rust and
	 * TypeScript SDKs' tables. {@code nes/start} creates its session and is answered on the
	 * connection, like {@code session/new}.
	 */
	private static final Map<String, MethodScope> METHOD_ROUTES = Tables.of(
			AcpSchema.METHOD_INITIALIZE, MethodScope.BOOTSTRAP,
			AcpSchema.METHOD_AUTHENTICATE, MethodScope.CONNECTION,
			AcpSchema.METHOD_LOGOUT, MethodScope.CONNECTION,
			AcpSchema.METHOD_SESSION_NEW, MethodScope.CONNECTION,
			AcpSchema.METHOD_SESSION_LIST, MethodScope.CONNECTION,
			AcpSchema.METHOD_PROVIDERS_LIST, MethodScope.CONNECTION,
			AcpSchema.METHOD_PROVIDERS_SET, MethodScope.CONNECTION,
			AcpSchema.METHOD_PROVIDERS_DISABLE, MethodScope.CONNECTION,
			"nes/start", MethodScope.CONNECTION,
			"mcp/message", MethodScope.CONNECTION,
			AcpSchema.METHOD_CANCEL_REQUEST, MethodScope.CONNECTION,
			AcpSchema.METHOD_SESSION_LOAD, MethodScope.SESSION_ANSWERED_ON_CONNECTION,
			AcpSchema.METHOD_SESSION_RESUME, MethodScope.SESSION_ANSWERED_ON_CONNECTION,
			AcpSchema.METHOD_SESSION_PROMPT, MethodScope.SESSION,
			AcpSchema.METHOD_SESSION_CANCEL, MethodScope.SESSION,
			AcpSchema.METHOD_SESSION_SET_MODE, MethodScope.SESSION,
			AcpSchema.METHOD_SESSION_SET_CONFIG_OPTION, MethodScope.SESSION,
			AcpSchema.METHOD_SESSION_CLOSE, MethodScope.SESSION,
			AcpSchema.METHOD_SESSION_DELETE, MethodScope.SESSION,
			AcpSchema.METHOD_SESSION_FORK, MethodScope.SESSION,
			"nes/suggest", MethodScope.SESSION,
			"nes/accept", MethodScope.SESSION,
			"nes/reject", MethodScope.SESSION,
			"nes/close", MethodScope.SESSION,
			"document/didOpen", MethodScope.SESSION,
			"document/didChange", MethodScope.SESSION,
			"document/didClose", MethodScope.SESSION,
			"document/didSave", MethodScope.SESSION,
			"document/didFocus", MethodScope.SESSION);

	/** A {@code Map<String, MethodScope>} table, unmodifiable, in the order given. */
	private static Map<String, MethodScope> methodRoutes(Object... methodAndScope) {
		Map<String, MethodScope> table = new LinkedHashMap<>();
		for (int i = 0; i < methodAndScope.length; i += 2) {
			table.put((String) methodAndScope[i], (MethodScope) methodAndScope[i + 1]);
		}
		return Collections.unmodifiableMap(table);
	}

	/** Where a client request was posted, and where its response is expected. */
	static final class OutboundRequestRoute {
		private final RequestKind kind;
		private final RouteScope requestScope;
		private final RouteScope responseScope;
		public OutboundRequestRoute(RequestKind kind,
				RouteScope requestScope,
				RouteScope responseScope) {
			this.kind = kind;
			this.requestScope = requestScope;
			this.responseScope = responseScope;
		}
		public RequestKind kind() { return kind; }
		public RouteScope requestScope() { return requestScope; }
		public RouteScope responseScope() { return responseScope; }

	}

	/**
	 * How to deliver an inbound message.
	 */
	static final class InboundRoute {
		private final boolean newSessionResponse;
		private final @Nullable Object answeredRequestId;
		/**
		 * @param newSessionResponse the message answers {@code session/new}, whose session stream
		 * must be opened before the response is delivered
		 * @param answeredRequestId the id of the client request the message answers, to forget
		 * once it is delivered, or null
		 */
		public InboundRoute(boolean newSessionResponse,
				@Nullable Object answeredRequestId) {
			this.newSessionResponse = newSessionResponse;
			this.answeredRequestId = answeredRequestId;
		}
		public boolean newSessionResponse() { return newSessionResponse; }
		public @Nullable Object answeredRequestId() { return answeredRequestId; }

		static final InboundRoute DELIVER = new InboundRoute(false, null);

	
	}

	private final AcpJsonMapper jsonMapper;

	// Client-originated request id -> where the eventual SSE response is expected.
	private final Map<Object, OutboundRequestRoute> outboundRequestRoutes = new ConcurrentHashMap<>();

	// Agent-originated request id -> HTTP scope required for the later client POST response.
	private final Map<Object, RouteScope> inboundRequestRoutes = new ConcurrentHashMap<>();

	StreamableHttpRoutes(AcpJsonMapper jsonMapper) {
		this.jsonMapper = jsonMapper;
	}

	/**
	 * The scope to post an outbound message in. A client request's expected response route
	 * is recorded as a side effect.
	 */
	RouteScope resolveOutbound(JSONRPCMessage message) {
		if (message instanceof AcpSchema.JSONRPCResponse) {
			AcpSchema.JSONRPCResponse response = (AcpSchema.JSONRPCResponse) message;
			return responseScope(response);
		}
		if (message instanceof AcpSchema.JSONRPCRequest) {
			AcpSchema.JSONRPCRequest request = (AcpSchema.JSONRPCRequest) message;
			RouteScope requestScope = requestScope(request.method(), request.params());
			if (request.id() != null) {
				outboundRequestRoutes.put(request.id(), new OutboundRequestRoute(requestKind(request.method()),
						requestScope, responseScope(request.method(), requestScope)));
			}
			return requestScope;
		}
		if (message instanceof AcpSchema.JSONRPCNotification) {
			AcpSchema.JSONRPCNotification notification = (AcpSchema.JSONRPCNotification) message;
			return requestScope(notification.method(), notification.params());
		}
		throw new AcpConnectionException("Unsupported outbound JSON-RPC message type: " + message);
	}

	/** The scope of the agent request this client response answers. */
	private RouteScope responseScope(AcpSchema.JSONRPCResponse response) {
		if (response.id() == null) {
			// The answer to an agent request posted with "id": null, which was never
			// routed (a ConcurrentMap holds no null key).
			return RouteScope.connection();
		}
		RouteScope scope = inboundRequestRoutes.get(response.id());
		if (scope == null) {
			throw new AcpConnectionException("Cannot route outbound response with unknown id " + response.id());
		}
		return scope;
	}

	private RouteScope requestScope(String method, @Nullable Object params) {
		MethodScope methodScope = METHOD_ROUTES.get(method);
		if (methodScope == null) {
			return inferredScope(method, params);
		}
		switch (methodScope) {
			case BOOTSTRAP:
				return RouteScope.bootstrap();
			case CONNECTION:
				return RouteScope.connection();
			default:
				return RouteScope.session(requireSessionId(params, method));
		}
	}

	/**
	 * A method outside ACP v1, such as an extension method: session-scoped when its params
	 * name a session, else connection-scoped.
	 */
	private RouteScope inferredScope(String method, @Nullable Object params) {
		Optional<String> sessionId = extractSessionId(params);
		logger.debug("Routing method '{}' by its params: {}", method,
				sessionId.isPresent() ? "session-scoped" : "connection-scoped");
		return sessionId.map(RouteScope::session).orElseGet(RouteScope::connection);
	}

	private static RequestKind requestKind(String method) {
		switch (method) {
			case AcpSchema.METHOD_INITIALIZE:
				return RequestKind.INITIALIZE;
			case AcpSchema.METHOD_SESSION_NEW:
				return RequestKind.SESSION_NEW;
			case AcpSchema.METHOD_SESSION_LOAD:
			case AcpSchema.METHOD_SESSION_RESUME:
				return RequestKind.SESSION_LOAD;
			default:
				return RequestKind.GENERIC;
		}
	}

	/**
	 * Where the response to a client request is expected: on the connection stream for
	 * {@code session/load} and {@code session/resume}, else in the request's own scope.
	 */
	private static RouteScope responseScope(String method, RouteScope requestScope) {
		return METHOD_ROUTES.get(method) == MethodScope.SESSION_ANSWERED_ON_CONNECTION ? RouteScope.connection()
				: requestScope;
	}

	private Optional<String> extractSessionId(@Nullable Object params) {
		if (params == null) {
			return Optional.empty();
		}
		Map<?, ?> paramsMap = jsonMapper.convertValue(params, Map.class);
		Object sessionId = paramsMap.get("sessionId");
		return sessionId == null ? Optional.empty() : Optional.of(sessionId.toString());
	}

	private String requireSessionId(@Nullable Object params, String method) {
		return extractSessionId(params)
			.filter(sessionId -> !Strings.isBlank(sessionId))
			.orElseThrow(() -> new AcpConnectionException("Missing sessionId for outbound method " + method));
	}

	/**
	 * The message is posted on the connection although it was routed to a session the
	 * server does not know: its reply comes on the connection stream.
	 */
	void postedIn(JSONRPCMessage message, RouteScope postScope) {
		if (!(message instanceof AcpSchema.JSONRPCRequest)) {
			return;
		}
		AcpSchema.JSONRPCRequest request = (AcpSchema.JSONRPCRequest) message;
		if (request.id() == null || postScope.isSession()) {
			return;
		}
		outboundRequestRoutes.computeIfPresent(request.id(),
				(id, route) -> new OutboundRequestRoute(route.kind(), postScope, postScope));
	}

	/** The message was posted: an answered agent request needs no route any more. */
	void posted(JSONRPCMessage message) {
		if (!(message instanceof AcpSchema.JSONRPCResponse)) {
			return;
		}
		AcpSchema.JSONRPCResponse response = (AcpSchema.JSONRPCResponse) message;
		if (response.id() != null) {
			inboundRequestRoutes.remove(response.id());
		}
	}

	/** The message could not be posted: no response to a failed client request will come. */
	void postFailed(JSONRPCMessage message) {
		if (!(message instanceof AcpSchema.JSONRPCRequest)) {
			return;
		}
		AcpSchema.JSONRPCRequest request = (AcpSchema.JSONRPCRequest) message;
		if (request.id() != null) {
			outboundRequestRoutes.remove(request.id());
		}
	}

	/**
	 * Routes a message that arrived on the SSE stream of {@code actualScope}: an agent
	 * request records the scope its answer must be posted in; a response is matched to the
	 * client request it answers.
	 */
	InboundRoute routeInbound(RouteScope actualScope, JSONRPCMessage message) {
		if (message instanceof AcpSchema.JSONRPCResponse) {
			AcpSchema.JSONRPCResponse response = (AcpSchema.JSONRPCResponse) message;
			return routeResponse(actualScope, response);
		}
		if (message instanceof AcpSchema.JSONRPCRequest && ((AcpSchema.JSONRPCRequest) message).id() != null) {
			AcpSchema.JSONRPCRequest request = (AcpSchema.JSONRPCRequest) message;
			inboundRequestRoutes.put(request.id(), actualScope);
		}
		return InboundRoute.DELIVER;
	}

	private InboundRoute routeResponse(RouteScope actualScope, AcpSchema.JSONRPCResponse response) {
		Object responseId = response.id();
		if (responseId == null) {
			// JSON-RPC's answer to a request the agent could not parse: no route to match.
			return InboundRoute.DELIVER;
		}
		OutboundRequestRoute expectedRoute = outboundRequestRoutes.get(responseId);
		if (expectedRoute == null) {
			return InboundRoute.DELIVER;
		}
		if (!Objects.equals(expectedRoute.responseScope(), actualScope)) {
			// Peers differ on which stream carries session/load and session/resume replies
			// (the Rust server uses the session stream, TypeScript the connection stream).
			// The reply is still ours by id: deliver it.
			logger.warn("Response id {} arrived on {} but was expected on {}; delivering it anyway", responseId,
					actualScope, expectedRoute.responseScope());
		}
		return new InboundRoute(expectedRoute.kind() == RequestKind.SESSION_NEW, responseId);
	}

	/** Forgets a client request whose response has been delivered. */
	void answered(Object requestId) {
		outboundRequestRoutes.remove(requestId);
	}

	/** Whether a client request still awaits its response on the stream of this scope. */
	boolean hasPendingResponseFor(RouteScope scope) {
		return outboundRequestRoutes.values()
			.stream()
			.anyMatch(route -> Objects.equals(route.responseScope(), scope));
	}

	/** The methods routed from {@link #METHOD_ROUTES}; any other method is routed by inference. */
	static Set<String> routedMethods() {
		return METHOD_ROUTES.keySet();
	}

	void clear() {
		inboundRequestRoutes.clear();
		outboundRequestRoutes.clear();
	}

}
