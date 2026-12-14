/*
 * Copyright 2025-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.agent;

import java.util.Objects;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.ArrayList;

import com.agentclientprotocol.sdk.json.TypeRef;
import com.agentclientprotocol.sdk.util.Tables;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;

/**
 * The JSON-RPC methods an agent serves, held as data: for each method, the type its params
 * are read as and the handler that answers them. The {@link AcpAgent} builders collect one
 * registration per handler they are given (a second one for the same method throws
 * {@link IllegalStateException}); {@link DefaultAcpAsyncAgent} installs them in its session when
 * it starts.
 *
 * @author Mark Pollack
 */
final class AgentHandlers {

	/** Reads params as the raw JSON value, for the untyped extension handlers. */
	static final TypeRef<Object> RAW_PARAMS = new TypeRef<Object>() {
	};

	/**
	 * Answers one inbound request, already read into its request type.
	 * @param <T> the request type
	 */
	@FunctionalInterface
	interface RequestHandler<T> {

		/**
		 * Answers the request.
		 * @param request the request
		 * @param agent the agent serving it, for handlers that act back on the client
		 * (a prompt handler's {@link PromptContext})
		 * @return the response
		 */
		Mono<?> handle(T request, AcpAsyncAgent agent);

	}

	/**
	 * Handles one inbound notification, already read into its type.
	 * @param <T> the notification type
	 */
	@FunctionalInterface
	interface NotificationHandler<T> {

		/**
		 * Handles the notification.
		 * @param notification the notification
		 * @param agent the agent that received it, for handlers that act back on the client
		 * @return a {@code Mono} that completes when the notification is handled
		 */
		Mono<Void> handle(T notification, AcpAsyncAgent agent);

	}

	/**
	 * One request method: its name, the type its params are read as, and its handler.
	 */
	static final class Request<T> {
		private final String method;
		private final TypeRef<T> requestType;
		private final RequestHandler<T> handler;
		public Request(String method,
				TypeRef<T> requestType,
				RequestHandler<T> handler) {
			this.method = method;
			this.requestType = requestType;
			this.handler = handler;
		}
		public String method() { return method; }
		public TypeRef<T> requestType() { return requestType; }
		public RequestHandler<T> handler() { return handler; }

	}

	/**
	 * One notification method: its name, the type its params are read as, and its handler.
	 */
	static final class Notification<T> {
		private final String method;
		private final TypeRef<T> notificationType;
		private final NotificationHandler<T> handler;
		public Notification(String method,
				TypeRef<T> notificationType,
				NotificationHandler<T> handler) {
			this.method = method;
			this.notificationType = notificationType;
			this.handler = handler;
		}
		public String method() { return method; }
		public TypeRef<T> notificationType() { return notificationType; }
		public NotificationHandler<T> handler() { return handler; }

	}

	private final Map<String, Request<?>> requests = new LinkedHashMap<>();

	private final Map<String, Notification<?>> notifications = new LinkedHashMap<>();

	<T> void request(String method, TypeRef<T> requestType, RequestHandler<T> handler) {
		if (requests.putIfAbsent(method, new Request<>(method, requestType, handler)) != null) {
			throw alreadyRegistered(method, "extRequestHandler");
		}
	}

	<T> void notification(String method, TypeRef<T> notificationType, NotificationHandler<T> handler) {
		if (notifications.putIfAbsent(method, new Notification<>(method, notificationType, handler)) != null) {
			throw alreadyRegistered(method, "extNotificationHandler");
		}
	}

	/** A copy, to which a built agent's defaults are added without changing the builder's. */
	AgentHandlers copy() {
		AgentHandlers copy = new AgentHandlers();
		copy.requests.putAll(this.requests);
		copy.notifications.putAll(this.notifications);
		return copy;
	}

	/**
	 * A copy with the handlers a built agent has when its builder registered none for them:
	 * {@code initialize}, answered with the capabilities the registered handlers imply
	 * ({@link DefaultInitialize}), and {@code session/new}, answered with a generated session ID,
	 * since every agent must support it (ACP v1, initialization, baseline).
	 * @param agentInfo the agent's name and version for the default {@code initialize} answer
	 * @return the handlers a built agent serves
	 */
	AgentHandlers withDefaults(AcpSchema.@Nullable Implementation agentInfo) {
		java.util.Set<String> methods = requestMethods();
		AgentHandlers built = copy();
		if (!methods.contains(AcpSchema.METHOD_INITIALIZE)) {
			built.request(AcpSchema.METHOD_INITIALIZE, new TypeRef<AcpSchema.InitializeRequest>() {
			}, (request, agent) -> Mono.just(DefaultInitialize.respond(methods, agentInfo, request)));
		}
		if (!methods.contains(AcpSchema.METHOD_SESSION_NEW)) {
			built.request(AcpSchema.METHOD_SESSION_NEW, new TypeRef<AcpSchema.NewSessionRequest>() {
			}, (request, agent) -> Mono.fromSupplier(AcpSchema.NewSessionResponse::withGeneratedId));
		}
		return built;
	}

	/** The request methods with a registered handler. */
	java.util.Set<String> requestMethods() {
		return Collections.unmodifiableSet(new HashSet<>(requests.keySet()));
	}

	/** A second handler for a method: a mistake, which would silently replace the first. */
	private static IllegalStateException alreadyRegistered(String method, String extensionSetter) {
		String setter = SETTERS.getOrDefault(method, extensionSetter + "(\"" + method + "\", ...)");
		return new IllegalStateException("A handler for " + method + " is already registered; " + setter
				+ " was called twice on this builder");
	}

	/** The builder setter that registers each ACP method's handler, for error messages. */
	private static final Map<String, String> SETTERS = Tables.of(
			AcpSchema.METHOD_INITIALIZE, "initializeHandler",
			AcpSchema.METHOD_AUTHENTICATE, "authenticateHandler",
			AcpSchema.METHOD_LOGOUT, "logoutHandler",
			AcpSchema.METHOD_SESSION_NEW, "newSessionHandler",
			AcpSchema.METHOD_SESSION_LOAD, "loadSessionHandler",
			AcpSchema.METHOD_SESSION_PROMPT, "promptHandler",
			AcpSchema.METHOD_SESSION_SET_MODE, "setSessionModeHandler",
			AcpSchema.METHOD_SESSION_LIST, "listSessionsHandler",
			AcpSchema.METHOD_SESSION_CLOSE, "closeSessionHandler",
			AcpSchema.METHOD_SESSION_DELETE, "deleteSessionHandler",
			AcpSchema.METHOD_SESSION_RESUME, "resumeSessionHandler",
			AcpSchema.METHOD_SESSION_FORK, "forkSessionHandler",
			AcpSchema.METHOD_SESSION_SET_CONFIG_OPTION, "setSessionConfigOptionHandler",
			AcpSchema.METHOD_PROVIDERS_LIST, "listProvidersHandler",
			AcpSchema.METHOD_PROVIDERS_SET, "setProviderHandler",
			AcpSchema.METHOD_PROVIDERS_DISABLE, "disableProviderHandler",
			AcpSchema.METHOD_SESSION_CANCEL, "cancelHandler");

	/** A snapshot: registrations made after it do not reach an agent already built. */
	List<Request<?>> requests() {
		return Collections.unmodifiableList(new ArrayList<>(requests.values()));
	}

	/** A snapshot: registrations made after it do not reach an agent already built. */
	List<Notification<?>> notifications() {
		return Collections.unmodifiableList(new ArrayList<>(notifications.values()));
	}

}
