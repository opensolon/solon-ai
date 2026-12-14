/*
 * Copyright 2025-2025 the original author or authors.
 */

package com.agentclientprotocol.sdk.spec;

import java.util.Objects;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Collections;

import com.agentclientprotocol.sdk.error.AcpConnectionException;
import com.agentclientprotocol.sdk.error.AcpErrorCodes;
import com.agentclientprotocol.sdk.identity.AcpIdentity;
import com.agentclientprotocol.sdk.identity.AcpIdentityContext;
import com.agentclientprotocol.sdk.identity.AcpSessionOwners;
import com.agentclientprotocol.sdk.identity.Attributed;
import com.agentclientprotocol.sdk.util.AcpSchedulers;
import com.agentclientprotocol.sdk.util.Assert;
import com.agentclientprotocol.sdk.util.HandlerFailures;
import com.agentclientprotocol.sdk.json.TypeRef;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * Agent-side implementation of the ACP (Agent Client Protocol) session that manages
 * bidirectional JSON-RPC communication between agents and clients. This is the agent-side
 * counterpart to {@link AcpClientSession}.
 *
 * <p>
 * The session manages:
 * <ul>
 * <li>Request/response handling with unique message IDs</li>
 * <li>Notification processing</li>
 * <li>Message timeout management</li>
 * <li>Transport layer abstraction</li>
 * <li>Single-turn enforcement (only one prompt active at a time per session; a turn ends
 * with its prompt's response, also after {@code session/cancel})</li>
 * <li>Session ownership: the identity of the request that created a session is recorded, and an
 * {@link AcpSessionOwners} check runs before every session-scoped request and
 * {@code session/cancel}</li>
 * </ul>
 *
 * <p>
 * Each inbound message is handled with the {@link AcpIdentity} its transport carried beside it in
 * the Reactor context ({@link AcpIdentityContext}), and only that one: an in-process or HTTP
 * transport supplies it, stdio none. Handlers read it from their subscription's context.
 * </p>
 *
 * <p>
 * This is the agent-side session that receives requests from clients (initialize,
 * newSession, prompt, etc.) and sends requests to clients (readTextFile, writeTextFile,
 * requestPermission, etc.)
 * </p>
 *
 * @author Mark Pollack
 */
public class AcpAgentSession implements AcpSession {

	private static final Logger logger = LoggerFactory.getLogger(AcpAgentSession.class);

	/** Transport layer implementation for message exchange */
	private final AcpAgentTransport transport;

	/** Requests and notifications sent to the client, and the requests waiting for a response */
	private final OutboundMessages outbound;

	/** Map of request handlers keyed by method name */
	private final ConcurrentHashMap<String, RequestHandler<?>> requestHandlers = new ConcurrentHashMap<>();

	/** Map of notification handlers keyed by method name */
	private final ConcurrentHashMap<String, NotificationHandler> notificationHandlers = new ConcurrentHashMap<>();

	/** Requests from the client still being handled, which a $/cancel_request can cancel */
	private final InboundRequests inbound = new InboundRequests();

	/** The notification methods without a handler already logged at WARN on this session. */
	private final UnhandledNotifications unhandledNotifications = new UnhandledNotifications();

	/** Session ownership: who created each session, and who may act on it. */
	private final SessionGuard sessionGuard;

	/** Single-turn enforcement: the active prompt of each logical ACP sessionId. */
	private final ActivePrompts activePrompts = new ActivePrompts();

	/** The cancel grace period and maximum prompt duration of each prompt. */
	private final PromptDeadlines promptDeadlines;

	/**
	 * Set when the transport's {@code start()} fails (already started, port in use, ...).
	 * Requests to the client are then failed immediately with the cause.
	 */
	private volatile @Nullable Throwable startFailure;

	/**
	 * Functional interface for handling incoming JSON-RPC requests. Implementations
	 * should process the request parameters and return a response.
	 *
	 * @param <T> Response type
	 */
	@FunctionalInterface
	public interface RequestHandler<T> {

		/**
		 * Handles an incoming request with the given parameters.
		 * @param params The request parameters; an omitted params arrives as an empty
		 * object
		 * @return A Mono containing the response object; it must not complete empty
		 */
		Mono<T> handle(Object params);

	}

	/**
	 * Functional interface for handling incoming JSON-RPC notifications. Implementations
	 * should process the notification parameters without returning a response.
	 */
	@FunctionalInterface
	public interface NotificationHandler {

		/**
		 * Handles an incoming notification with the given parameters.
		 * @param params The notification parameters; an omitted params arrives as an empty
		 * object
		 * @return A Mono that completes when the notification is processed
		 */
		Mono<Void> handle(Object params);

	}

	/**
	 * Creates a new AcpAgentSession with the specified configuration and handlers, and the
	 * default prompt timeouts ({@link PromptTimeouts#DEFAULTS}).
	 * @param requestTimeout Duration to wait for responses
	 * @param transport Transport implementation for message exchange
	 * @param requestHandlers Map of method names to request handlers
	 * @param notificationHandlers Map of method names to notification handlers
	 */
	public AcpAgentSession(Duration requestTimeout, AcpAgentTransport transport,
			Map<String, RequestHandler<?>> requestHandlers, Map<String, NotificationHandler> notificationHandlers) {
		this(requestTimeout, transport, requestHandlers, notificationHandlers, PromptTimeouts.DEFAULTS);
	}

	/**
	 * Creates a new AcpAgentSession with the specified configuration and handlers.
	 * @param requestTimeout Duration to wait for responses
	 * @param transport Transport implementation for message exchange
	 * @param requestHandlers Map of method names to request handlers
	 * @param notificationHandlers Map of method names to notification handlers
	 * @param promptTimeouts when the session answers a prompt its handler has not: the cancel
	 * grace period and the maximum prompt duration
	 */
	public AcpAgentSession(Duration requestTimeout, AcpAgentTransport transport,
			Map<String, RequestHandler<?>> requestHandlers, Map<String, NotificationHandler> notificationHandlers,
			PromptTimeouts promptTimeouts) {
		this(requestTimeout, transport, requestHandlers, notificationHandlers, promptTimeouts, new AcpSessionOwners());
	}

	/**
	 * Creates a new AcpAgentSession with the specified configuration, handlers and session
	 * ownership.
	 * @param requestTimeout Duration to wait for responses
	 * @param transport Transport implementation for message exchange
	 * @param requestHandlers Map of method names to request handlers
	 * @param notificationHandlers Map of method names to notification handlers
	 * @param promptTimeouts when the session answers a prompt its handler has not: the cancel
	 * grace period and the maximum prompt duration
	 * @param sessionOwners where the creator of each session is recorded, which agents built by one
	 * factory share, and the check asked before every session-scoped request and
	 * {@code session/cancel}
	 */
	public AcpAgentSession(Duration requestTimeout, AcpAgentTransport transport,
			Map<String, RequestHandler<?>> requestHandlers, Map<String, NotificationHandler> notificationHandlers,
			PromptTimeouts promptTimeouts, AcpSessionOwners sessionOwners) {
		this(requestTimeout, transport, requestHandlers, notificationHandlers,
				deadlines(promptTimeouts, AcpSchedulers::after), new SessionGuard(sessionOwners));
	}

	/** As above, with the timer the prompt deadlines run on (a virtual-time one in tests). */
	AcpAgentSession(Duration requestTimeout, AcpAgentTransport transport,
			Map<String, RequestHandler<?>> requestHandlers, Map<String, NotificationHandler> notificationHandlers,
			PromptTimeouts promptTimeouts, Function<Duration, Mono<?>> timer) {
		this(requestTimeout, transport, requestHandlers, notificationHandlers, deadlines(promptTimeouts, timer),
				new SessionGuard(new AcpSessionOwners()));
	}

	private AcpAgentSession(Duration requestTimeout, AcpAgentTransport transport,
			Map<String, RequestHandler<?>> requestHandlers, Map<String, NotificationHandler> notificationHandlers,
			PromptDeadlines promptDeadlines, SessionGuard sessionGuard) {

		Assert.notNull(requestTimeout, "The requestTimeout can not be null");
		Assert.notNull(transport, "The transport can not be null");
		Assert.notNull(requestHandlers, "The requestHandlers can not be null");
		Assert.notNull(notificationHandlers, "The notificationHandlers can not be null");

		this.transport = transport;
		this.sessionGuard = sessionGuard;
		this.promptDeadlines = promptDeadlines;
		this.outbound = new OutboundMessages(transport, requestTimeout, () -> this.startFailure,
				AcpAgentSession::notStarted, "client");
		this.requestHandlers.putAll(requestHandlers);
		this.notificationHandlers.putAll(notificationHandlers);

		// The identity is the one the transport wrote into the message's context, and no other.
		this.transport.start(mono -> mono.flatMap(message -> Mono
			.deferContextual(ctx -> handle(message, AcpIdentityContext.read(ctx).orElse(null)))))
			.subscribe(v -> {
		}, this::onStartFailure);

		// A transport that refuses synchronously (every transport does when asked to start
		// twice) fails construction rather than handing back a session that can never talk.
		Throwable failure = this.startFailure;
		if (failure != null) {
			// A refusal to start at all (a reused transport) is a misuse, not a lost connection.
			throw new IllegalStateException("ACP agent transport is not started: " + failure.getMessage(), failure);
		}
	}

	/** The deadlines of the prompt timeouts, which must be given. */
	private static PromptDeadlines deadlines(PromptTimeouts promptTimeouts, Function<Duration, Mono<?>> timer) {
		Assert.notNull(promptTimeouts, "The promptTimeouts can not be null");
		return new PromptDeadlines(promptTimeouts, timer);
	}

	private void onStartFailure(Throwable error) {
		this.startFailure = error;
		logger.error("ACP agent transport failed to start; every request on this session will fail: {}",
				error.getMessage());
		dismissPendingResponses(error);
	}

	private static AcpConnectionException notStarted(Throwable cause) {
		return new AcpConnectionException("ACP agent transport is not started: " + cause.getMessage(), cause);
	}

	private void dismissPendingResponses() {
		dismissPendingResponses(null);
	}

	private void dismissPendingResponses(@Nullable Throwable cause) {
		this.outbound.dismissPending(cause);
	}

	/**
	 * Handles an incoming JSON-RPC message and returns an optional response message.
	 * @param message The incoming message
	 * @param identity who the transport says the message is from, or null
	 * @return A Mono containing the response message, or empty for notifications
	 */
	private Mono<AcpSchema.JSONRPCMessage> handle(AcpSchema.JSONRPCMessage message, @Nullable AcpIdentity identity) {
		if (message instanceof AcpSchema.JSONRPCResponse) {
			AcpSchema.JSONRPCResponse response = (AcpSchema.JSONRPCResponse) message;
			this.outbound.complete(response, identity);
			return Mono.empty();
		}
		if (message instanceof AcpSchema.JSONRPCRequest) {
			AcpSchema.JSONRPCRequest request = (AcpSchema.JSONRPCRequest) message;
			logger.debug("Received request method={} id={}", request.method(), request.id());
			// Mono.from widens the response Mono to the message type without an operator.
			// The whole answer is tracked, so a $/cancel_request races it inside one Mono.
			AtomicReference<ActivePrompts.@Nullable Turn> promptTurn = new AtomicReference<>();
			return Mono.from(this.inbound
				.track(request, handleIncomingRequest(request, promptTurn, identity),
						() -> whenCancelled(request, promptTurn.get()))
				.onErrorResume(error -> Mono.just(InboundMessages.error(request, error))));
		}
		if (message instanceof AcpSchema.JSONRPCNotification) {
			AcpSchema.JSONRPCNotification notification = (AcpSchema.JSONRPCNotification) message;
			logger.debug("Received notification method={}", notification.method());
			return handleIncomingNotification(notification, identity).then(Mono.empty());
		}
		logger.warn("Received unknown message type: {}", message.getClass().getName());
		return Mono.empty();
	}

	/**
	 * Handles an incoming JSON-RPC request by routing it to the appropriate handler.
	 * For session/prompt requests, enforces single-turn semantics.
	 * @param request The incoming JSON-RPC request
	 * @return A Mono containing the JSON-RPC response
	 */
	private Mono<AcpSchema.JSONRPCResponse> handleIncomingRequest(AcpSchema.JSONRPCRequest request,
			AtomicReference<ActivePrompts.@Nullable Turn> promptTurn, @Nullable AcpIdentity identity) {
		return Mono.defer(() -> {
			RequestHandler<?> handler = this.requestHandlers.get(request.method());
			if (handler == null) {
				MethodNotFoundError error = getMethodNotFoundError(request.method());
				return Mono.just(InboundMessages.error(request, AcpErrorCodes.METHOD_NOT_FOUND, error.message(),
						error.data()));
			}

			// Session ownership, before anything else is done for the request: a session the
			// caller may not use reads as one that does not exist.
			String denied = this.sessionGuard.denied(request.method(), request.params(), identity);
			if (denied != null) {
				return Mono.just(InboundMessages.error(request, AcpErrorCodes.RESOURCE_NOT_FOUND,
						AcpErrorCodes.getDescription(AcpErrorCodes.RESOURCE_NOT_FOUND), Collections.singletonMap("sessionId", denied)));
			}

			// Single-turn enforcement for session/prompt requests
			if (AcpSchema.METHOD_SESSION_PROMPT.equals(request.method())) {
				String sessionId = extractSessionId(request.params());
				ActivePrompts.Turn turn = activePrompts.tryStart(sessionId, request.id());
				if (turn == null) {
					// -32600, not -32000: ACP v1 defines -32000 as "Authentication required".
					return Mono.just(InboundMessages.error(request, AcpErrorCodes.INVALID_REQUEST,
							"There is already an active prompt on session " + sessionId,
							Collections.singletonMap("sessionId", sessionId)));
				}
				promptTurn.set(turn);

				// The turn ends before the response is published (#14): see
				// ActivePrompts.endBeforePublishing. Mono.defer keeps a handler that throws
				// synchronously from holding the turn forever: the throw becomes an error
				// signal that passes through the release.
				// The deadlines may answer instead of the handler; either answer passes
				// through the release.
				// Once session/cancel was received, the prompt answers stop reason cancelled,
				// whatever its handler returns or fails with (ACP v1, prompt turn, Cancellation).
				return activePrompts.endBeforePublishing(turn, promptDeadlines.answer(turn, request,
						InboundMessages.requireResult(HandlerFailures.invoke(() -> handler.handle(InboundMessages.paramsOrEmpty(request.params()))),
								request.method())
							.map(result -> InboundMessages.result(request, cancelledIfCancelling(turn, request, result)))
							.onErrorResume(error -> turn.answer().isCancelling(),
									error -> Mono.just(cancelledPromptAfterFailure(request, error)))));
			}

			Mono<AcpSchema.JSONRPCResponse> response = InboundMessages
				.requireResult(HandlerFailures.invoke(() -> handler.handle(InboundMessages.paramsOrEmpty(request.params()))),
						request.method())
				.map(result -> this.sessionGuard.visible(request.method(), result, identity))
				.doOnNext(result -> this.sessionGuard.answered(request.method(), request.params(), result, identity))
				.map(result -> InboundMessages.result(request, result));
			if (AcpSchema.METHOD_SESSION_CLOSE.equals(request.method())) {
				return cancelOngoingWork(extractSessionId(request.params())).then(response);
			}
			return response;
		});
	}

	/**
	 * Cancels a closing session's ongoing work as if session/cancel had been received (ACP
	 * v1, CloseSessionRequest: the agent must cancel any ongoing work related to the
	 * session, treating it as if session/cancel was called, and then free its resources):
	 * the session/cancel handler is told, and an active prompt is cancelled and answers
	 * cancelled. Completes once that prompt's turn has ended, so the close handler frees
	 * the session after its work has stopped.
	 */
	private Mono<Void> cancelOngoingWork(String sessionId) {
		ActivePrompts.Turn turn = this.activePrompts.current(sessionId);
		this.activePrompts.cancel(sessionId);
		Mono<Void> cancelHandler = Mono.empty();
		if (this.notificationHandlers.containsKey(AcpSchema.METHOD_SESSION_CANCEL)) {
			cancelHandler = InboundMessages.deliver(logger,
					new AcpSchema.JSONRPCNotification(AcpSchema.JSONRPC_VERSION, AcpSchema.METHOD_SESSION_CANCEL,
							Collections.singletonMap("sessionId", sessionId)),
					this.notificationHandlers, NotificationHandler::handle,
					this.unhandledNotifications);
		}
		return turn == null ? cancelHandler : cancelHandler.then(turn.ended());
	}

	/**
	 * The answer to a request a $/cancel_request cancelled: -32800, except for a prompt
	 * already cancelled by session/cancel, which must answer stop reason cancelled (ACP v1,
	 * prompt turn, Cancellation).
	 */
	private static AcpSchema.JSONRPCResponse whenCancelled(AcpSchema.JSONRPCRequest request,
			ActivePrompts.@Nullable Turn promptTurn) {
		if (promptTurn != null && promptTurn.answer().isCancelling()) {
			return cancelledPrompt(request);
		}
		return InboundRequests.cancelled(request);
	}

	private static AcpSchema.JSONRPCResponse cancelledPrompt(AcpSchema.JSONRPCRequest request) {
		return InboundMessages.result(request, new AcpSchema.PromptResponse(AcpSchema.StopReason.CANCELLED));
	}

	/**
	 * A prompt handler's answer, with stop reason {@code cancelled} once session/cancel was
	 * received for the prompt: the agent must then answer cancelled (ACP v1, prompt turn,
	 * Cancellation), also when its handler returned another stop reason. {@code _meta} is kept.
	 */
	private static Object cancelledIfCancelling(ActivePrompts.Turn turn, AcpSchema.JSONRPCRequest request,
			Object result) {
		if (!turn.answer().isCancelling() || !(result instanceof AcpSchema.PromptResponse)) {
			return result;
		}
		AcpSchema.PromptResponse response = (AcpSchema.PromptResponse) result;
		if (!AcpSchema.StopReason.CANCELLED.equals(response.stopReason())) {
			logger.debug("Prompt {} answered {} after session/cancel; sending cancelled", request.id(),
					response.stopReason());
			return new AcpSchema.PromptResponse(AcpSchema.StopReason.CANCELLED, response.meta());
		}
		return result;
	}

	/**
	 * The answer to a prompt whose handler failed after session/cancel: stop reason
	 * {@code cancelled}, whatever the failure (ACP v1, prompt turn, Cancellation: agents must
	 * catch the errors aborted work raises and answer cancelled). The failure is logged here.
	 */
	private static AcpSchema.JSONRPCResponse cancelledPromptAfterFailure(AcpSchema.JSONRPCRequest request,
			Throwable error) {
		logger.debug("Prompt {} failed after session/cancel; answering cancelled", request.id(), error);
		return cancelledPrompt(request);
	}

	/**
	 * Extracts the sessionId from request parameters, which arrive as a {@code Map} from
	 * the JSON transports and as the typed record from in-process transports.
	 */
	private String extractSessionId(@Nullable Object params) {
		// The typed records come from in-process callers, which no nullness checker may
		// have seen; a null key would fail the activePrompts map.
		if (params instanceof AcpSchema.PromptRequest) {
			AcpSchema.PromptRequest promptRequest = (AcpSchema.PromptRequest) params;
			return promptRequest.sessionId() != null ? promptRequest.sessionId() : "unknown";
		}
		if (params instanceof AcpSchema.CancelNotification) {
			AcpSchema.CancelNotification cancelNotification = (AcpSchema.CancelNotification) params;
			return cancelNotification.sessionId() != null ? cancelNotification.sessionId() : "unknown";
		}
		if (params instanceof AcpSchema.CloseSessionRequest) {
			AcpSchema.CloseSessionRequest closeSessionRequest = (AcpSchema.CloseSessionRequest) params;
			return closeSessionRequest.sessionId() != null ? closeSessionRequest.sessionId() : "unknown";
		}
		if (params instanceof Map<?, ?>) {
			Map<?, ?> map = (Map<?, ?>) params;
			Object sessionId = map.get("sessionId");
			return sessionId != null ? sessionId.toString() : "unknown";
		}
		return "unknown";
	}

	// CPD-OFF: one of two copies, so each transport and each session is self-contained; a
	// shared type would outlive both and couple them to one module's package.
	static final class MethodNotFoundError {
		private final String method;
		private final String message;
		private final @Nullable Object data;
		public MethodNotFoundError(String method,
				String message,
				@Nullable Object data) {
			this.method = method;
			this.message = message;
			this.data = data;
		}
		public String method() { return method; }
		public String message() { return message; }
		public @Nullable Object data() { return data; }

	}

	// CPD-ON

	private MethodNotFoundError getMethodNotFoundError(String method) {
		return new MethodNotFoundError(method, "Method not found: " + method, null);
	}

	/**
	 * Handles an incoming JSON-RPC notification by routing it to the appropriate handler.
	 * A session/cancel notification does not end the active prompt's turn: the cancelled
	 * prompt's response does (see ActivePrompts#cancel). A $/cancel_request cancels the
	 * request it names, which is then answered with -32800 unless it already answered; a
	 * cancelled prompt's turn ends before that answer is published.
	 * @param notification The incoming JSON-RPC notification
	 * @return A Mono that completes when the notification is processed
	 */
	private Mono<Void> handleIncomingNotification(AcpSchema.JSONRPCNotification notification,
			@Nullable AcpIdentity identity) {
		return Mono.defer(() -> {
			// $/cancel_request: answered by the session itself, never by a handler
			if (AcpSchema.METHOD_CANCEL_REQUEST.equals(notification.method())) {
				this.inbound.cancel(notification);
				return Mono.empty();
			}

			// A session notification for a session the sender may not use is dropped (logged by
			// the guard): a notification has no answer to carry the refusal.
			if (this.sessionGuard.denied(notification.method(), notification.params(), identity) != null) {
				return Mono.empty();
			}

			// session/cancel: the turn stays until the cancelled prompt answers
			if (AcpSchema.METHOD_SESSION_CANCEL.equals(notification.method())) {
				activePrompts.cancel(extractSessionId(notification.params()));
			}

			return InboundMessages.deliver(logger, notification, this.notificationHandlers, NotificationHandler::handle,
					this.unhandledNotifications);
		});
	}

	/**
	 * Sends a JSON-RPC request to the client and expects a response of type T.
	 * This is used for agent→client requests like fs/read_text_file, terminal/*, etc.
	 * @param <T> the type of the expected response
	 * @param method the name of the method to call on the client
	 * @param requestParams the parameters to send with the request
	 * @param typeRef the TypeReference describing the expected response type
	 * @return a Mono that will emit the response when received; an error response fails
	 * it with {@link AcpError}
	 */
	@Override
	public <T> Mono<T> sendRequest(String method, Object requestParams, TypeRef<T> typeRef) {
		return this.outbound.sendRequest(method, requestParams, typeRef);
	}

	/**
	 * Sends a JSON-RPC request to the client as
	 * {@link #sendRequest(String, Object, TypeRef, Duration)} does, and emits the result with the
	 * identity the client's transport carried beside its response: in process, the user who
	 * answered (see {@code AcpReply}); null over stdio and when the answer was not attributed.
	 * @param <T> the type of the expected response
	 * @param method the name of the method to call on the client
	 * @param requestParams the parameters to send with the request
	 * @param typeRef the TypeReference describing the expected response type
	 * @param timeout how long to wait for the response; {@code null} waits until it arrives
	 * @return a Mono emitting the result and who gave it; an error response fails it with
	 * {@link AcpError}
	 */
	public <T> Mono<Attributed<T>> sendRequestAttributed(String method, Object requestParams, TypeRef<T> typeRef,
			@Nullable Duration timeout) {
		return this.outbound.sendRequestAttributed(method, requestParams, typeRef, timeout);
	}

	/**
	 * Sends a JSON-RPC notification to the client.
	 * This is used for agent→client notifications like session/update.
	 * @param method the name of the notification method
	 * @param params the notification parameters
	 * @return a Mono that completes when the notification is sent
	 */
	@Override
	public Mono<Void> sendNotification(String method, @Nullable Object params) {
		return this.outbound.sendNotification(method, params);
	}

	/**
	 * Sends a JSON-RPC request to the client with a timeout of its own instead of the session's
	 * request timeout. The agent sends the requests that wait for the user this way
	 * ({@code session/request_permission}, {@code elicitation/create}), with its builder's
	 * {@code userResponseTimeout}. When {@code timeout} passes, the request fails with a
	 * {@link java.util.concurrent.TimeoutException} and the client is sent a
	 * {@code $/cancel_request}, as with the request timeout.
	 * @param <T> the type of the expected response
	 * @param method the name of the method to call on the client
	 * @param requestParams the parameters to send with the request
	 * @param typeRef the TypeReference describing the expected response type
	 * @param timeout how long to wait for the response; {@code null} waits until it arrives, the
	 * caller disposes the request, or the transport fails
	 * @return a Mono that will emit the response when received; an error response fails it with
	 * {@link AcpError}
	 */
	public <T> Mono<T> sendRequest(String method, Object requestParams, TypeRef<T> typeRef,
			@Nullable Duration timeout) {
		return this.outbound.sendRequest(method, requestParams, typeRef, timeout);
	}

	/**
	 * Checks if there is an active prompt being processed.
	 * @return true if a prompt is currently active
	 */
	public boolean hasActivePrompt() {
		return !activePrompts.isEmpty();
	}

	/**
	 * Checks if there is an active prompt being processed for the specified logical
	 * ACP session.
	 * @param sessionId the logical ACP session ID
	 * @return true if a prompt is currently active for the session
	 */
	public boolean hasActivePrompt(String sessionId) {
		Assert.hasText(sessionId, "The sessionId can not be empty");
		return activePrompts.isActive(sessionId);
	}

	/**
	 * Whether the prompt now running on {@code sessionId} has been answered, by its handler or by
	 * the session when a prompt deadline passed, as the session sees it later: the SDK's prompt
	 * contexts ask it before each update, since ACP requires a prompt's updates to precede its
	 * answer. The answer is about the prompt running at this call; when none is, it is always
	 * {@code false}.
	 * @param sessionId the logical ACP session ID
	 * @return a check, true once that prompt has been answered
	 */
	public BooleanSupplier promptAnswered(String sessionId) {
		Assert.hasText(sessionId, "The sessionId can not be empty");
		ActivePrompts.Turn turn = activePrompts.current(sessionId);
		if (turn == null) {
			return () -> false;
		}
		return turn::isAnswered;
	}

	/**
	 * Gets one active prompt session ID, if any.
	 *
	 * <p>
	 * This is a legacy aggregate view. When multiple logical ACP sessions are active on
	 * the same transport connection, the returned session ID is arbitrary.
	 * </p>
	 * @return one active session ID or null if no prompt is active
	 */
	public @Nullable String getActivePromptSessionId() {
		return activePrompts.anySessionId();
	}

	/**
	 * Gets the logical ACP session IDs that currently have active prompts.
	 * @return an immutable snapshot of active prompt session IDs
	 */
	public Set<String> getActivePromptSessionIds() {
		return activePrompts.sessionIds();
	}

	/**
	 * Closes the session gracefully, allowing pending operations to complete.
	 * @return A Mono that completes when the session is closed
	 */
	@Override
	public Mono<Void> closeGracefully() {
		return Mono.fromRunnable(() -> {
			this.inbound.cancelAll();
			activePrompts.clear();
			dismissPendingResponses();
		}).then(this.transport.closeGracefully());
	}

	/**
	 * Closes the session immediately, potentially interrupting pending operations.
	 */
	@Override
	public void close() {
		this.inbound.cancelAll();
		activePrompts.clear();
		dismissPendingResponses();
		transport.close();
	}

}
