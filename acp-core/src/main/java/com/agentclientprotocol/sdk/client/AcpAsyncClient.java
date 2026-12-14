/*
 * Copyright 2025-2025 the original author or authors.
 */

package com.agentclientprotocol.sdk.client;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.ArrayList;
import java.util.Collections;

import com.agentclientprotocol.sdk.annotation.UnstableAcpApi;
import com.agentclientprotocol.sdk.capabilities.NegotiatedCapabilities;
import com.agentclientprotocol.sdk.error.AcpVersionException;
import com.agentclientprotocol.sdk.identity.AcpIdentity;
import com.agentclientprotocol.sdk.identity.AcpIdentityCapture;
import com.agentclientprotocol.sdk.identity.AcpIdentityContext;
import com.agentclientprotocol.sdk.spec.AcpClientTransport;
import com.agentclientprotocol.sdk.json.TypeRef;
import com.agentclientprotocol.sdk.spec.AcpClientSession;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.agentclientprotocol.sdk.spec.AcpSession;
import com.agentclientprotocol.sdk.spec.ExtensionMethods;
import com.agentclientprotocol.sdk.util.Assert;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Mono;

/**
 * A connected ACP client with a Reactor API: it sends the agent requests (initialize, sessions,
 * prompts, config options, extension methods) and returns each answer as a {@code Mono}, while the
 * handlers registered on {@link AcpClient.AsyncSpec} answer the agent's requests. Get one from
 * {@code AcpClient.async(transport)...build()}. Use {@link AcpSyncClient} for the same calls as
 * blocking methods.
 *
 * <p>A client follows ACP's order: {@link #initialize()} first, {@link #authenticate} if the agent
 * requires it, then {@link #newSession}, {@link #loadSession} or {@link #resumeSession} for a
 * session ID, then {@link #prompt} as often as needed, one turn at a time per session. Finish with
 * {@link #closeGracefully()}.
 *
 * <pre>{@code
 * AcpAsyncClient client = AcpClient.async(transport)
 *     .sessionUpdateHandler(notification -> Mono.fromRunnable(
 *         () -> System.out.println(notification.update())))
 *     .build();
 *
 * client.initialize()
 *     .then(client.newSession(new AcpSchema.NewSessionRequest("/workspace", List.of())))
 *     .flatMap(session -> client.prompt(new AcpSchema.PromptRequest(session.sessionId(),
 *         List.of(new AcpSchema.TextContent("Fix the failing test")))))
 *     .doOnNext(response -> System.out.println(response.stopReason()))
 *     .then(client.closeGracefully())
 *     .block();
 * }</pre>
 *
 * <p>Calls send nothing until their {@code Mono} is subscribed. An error answer fails the
 * {@code Mono} with {@link com.agentclientprotocol.sdk.spec.AcpError}, whose {@code getCode()} is
 * the JSON-RPC error code. If the agent does not answer within the builder's request timeout (60
 * seconds by default), the {@code Mono} fails with a {@link java.util.concurrent.TimeoutException};
 * then, or when the caller disposes the {@code Mono} first, the client sends the agent a
 * {@code $/cancel_request}. {@link #prompt} is the exception: a turn has no time limit unless the
 * builder's {@code promptTimeout} sets one; to stop a turn and still get its answer, pass a
 * {@link CancellationSignal} to {@link #prompt(AcpSchema.PromptRequest, CancellationSignal)}. To
 * send a {@code $/cancel_request} and still wait for the answer, put
 * {@link com.agentclientprotocol.sdk.spec.RequestCancellation#cancelWhen} in the request's context.
 * Every call but {@link #initialize()} and the extension methods fails with
 * {@link IllegalStateException} until the agent has answered {@code initialize}, and a call that
 * needs a capability the agent did not advertise (see {@link #getAgentCapabilities()}) fails with
 * {@link com.agentclientprotocol.sdk.error.AcpCapabilityException}; neither is sent. Methods may be called from several threads at once, and a null
 * argument fails with {@link IllegalArgumentException}.
 *
 * @author Mark Pollack
 * @author Christian Tzolov
 * @see AcpClient
 * @see AcpSyncClient
 */
public class AcpAsyncClient {

	private static final Logger logger = LoggerFactory.getLogger(AcpAsyncClient.class);

	private static final TypeRef<AcpSchema.InitializeResponse> INITIALIZE_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.InitializeResponse>() {
	};

	private static final TypeRef<AcpSchema.AuthenticateResponse> AUTHENTICATE_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.AuthenticateResponse>() {
	};

	private static final TypeRef<AcpSchema.NewSessionResponse> NEW_SESSION_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.NewSessionResponse>() {
	};

	private static final TypeRef<AcpSchema.LoadSessionResponse> LOAD_SESSION_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.LoadSessionResponse>() {
	};

	private static final TypeRef<AcpSchema.SetSessionModeResponse> SET_SESSION_MODE_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.SetSessionModeResponse>() {
	};

	private static final TypeRef<AcpSchema.ListSessionsResponse> LIST_SESSIONS_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.ListSessionsResponse>() {
	};

	private static final TypeRef<AcpSchema.CloseSessionResponse> CLOSE_SESSION_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.CloseSessionResponse>() {
	};

	private static final TypeRef<AcpSchema.DeleteSessionResponse> DELETE_SESSION_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.DeleteSessionResponse>() {
	};

	private static final TypeRef<AcpSchema.LogoutResponse> LOGOUT_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.LogoutResponse>() {
	};

	private static final TypeRef<AcpSchema.ResumeSessionResponse> RESUME_SESSION_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.ResumeSessionResponse>() {
	};

	private static final TypeRef<AcpSchema.ForkSessionResponse> FORK_SESSION_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.ForkSessionResponse>() {
	};

	private static final TypeRef<AcpSchema.SetSessionConfigOptionResponse> SET_SESSION_CONFIG_OPTION_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.SetSessionConfigOptionResponse>() {
	};

	private static final TypeRef<AcpSchema.ListProvidersResponse> LIST_PROVIDERS_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.ListProvidersResponse>() {
	};

	private static final TypeRef<AcpSchema.SetProviderResponse> SET_PROVIDER_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.SetProviderResponse>() {
	};

	private static final TypeRef<AcpSchema.DisableProviderResponse> DISABLE_PROVIDER_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.DisableProviderResponse>() {
	};

	private static final TypeRef<Object> RAW_RESULT_TYPE_REF = new TypeRef<Object>() {
	};

	private static final TypeRef<AcpSchema.PromptResponse> PROMPT_RESPONSE_TYPE_REF = new TypeRef<AcpSchema.PromptResponse>() {
	};

	/**
	 * The underlying ACP session that handles request/response communication.
	 */
	private final AcpSession session;

	/**
	 * The transport layer for this client.
	 */
	private final AcpClientTransport transport;

	/**
	 * Client capabilities configured via the builder: the ones every initialize request
	 * advertises.
	 */
	private final AcpSchema.ClientCapabilities clientCapabilities;

	/**
	 * Client info configured via the builder, sent with every initialize request.
	 */
	private final AcpSchema.@Nullable Implementation clientInfo;

	/**
	 * Capabilities negotiated with the agent during initialization.
	 */
	private final AtomicReference<@Nullable NegotiatedCapabilities> agentCapabilities = new AtomicReference<>();

	/** The authentication methods the agent listed in its initialize answer */
	private final AtomicReference<List<AcpSchema.AuthMethod>> authMethods = new AtomicReference<>(Collections.<AcpSchema.AuthMethod>emptyList());

	/**
	 * The capabilities the client advertised in its last initialize request.
	 */
	private final AtomicReference<AcpSchema.@Nullable ClientCapabilities> advertisedCapabilities;

	/**
	 * How long a prompt turn may take, or null for no limit; prompts are not bound by the
	 * request timeout.
	 */
	private final @Nullable Duration promptTimeout;

	/**
	 * How long a session setup request may take: null when not set, which means the request
	 * timeout; zero for no limit.
	 */
	private final @Nullable Duration sessionSetupTimeout;

	/**
	 * Creates a new AcpAsyncClient with the given session and transport. Uses default
	 * client capabilities.
	 * @param session the ACP session for communication
	 * @param transport the transport layer for this client
	 */
	AcpAsyncClient(AcpSession session, AcpClientTransport transport) {
		this(session, transport, null);
	}

	/**
	 * Creates a new AcpAsyncClient with the given session, transport, and client
	 * capabilities.
	 * @param session the ACP session for communication
	 * @param transport the transport layer for this client
	 * @param clientCapabilities the client capabilities to use during initialization (may
	 * be null for defaults)
	 */
	AcpAsyncClient(AcpSession session, AcpClientTransport transport,
			AcpSchema.@Nullable ClientCapabilities clientCapabilities) {
		this(session, transport, clientCapabilities, null, new AtomicReference<>(), ClientTimeouts.DEFAULTS);
	}

	/**
	 * Creates a new AcpAsyncClient that records the capabilities it advertises when it
	 * initializes, so its handlers can honour them.
	 * @param session the ACP session for communication
	 * @param transport the transport layer for this client
	 * @param clientCapabilities the client capabilities to use during initialization (may
	 * be null for defaults)
	 * @param clientInfo the client info to send during initialization (may be null)
	 * @param advertisedCapabilities set to the capabilities of each initialize request
	 * the client sends
	 * @param timeouts the prompt and session setup timeouts; the session applies the request
	 * timeout
	 */
	AcpAsyncClient(AcpSession session, AcpClientTransport transport,
			AcpSchema.@Nullable ClientCapabilities clientCapabilities, AcpSchema.@Nullable Implementation clientInfo,
			AtomicReference<AcpSchema.@Nullable ClientCapabilities> advertisedCapabilities,
			ClientTimeouts timeouts) {
		Assert.notNull(session, "Session must not be null");
		Assert.notNull(transport, "Transport must not be null");
		this.session = session;
		this.transport = transport;
		this.clientCapabilities = clientCapabilities != null ? clientCapabilities : new AcpSchema.ClientCapabilities();
		this.clientInfo = clientInfo;
		this.advertisedCapabilities = advertisedCapabilities;
		this.promptTimeout = timeouts.promptTimeout();
		this.sessionSetupTimeout = timeouts.sessionSetupTimeout();
	}

	// --------------------------
	// Initialization
	// --------------------------

	/**
	 * Initializes the connection: the first request of the ACP lifecycle, sent once before any
	 * other. The client sends protocol version {@value AcpSchema#LATEST_PROTOCOL_VERSION} with the
	 * capabilities and client info set on the builder
	 * ({@link AcpClient.AsyncSpec#clientCapabilities}, {@link AcpClient.AsyncSpec#clientInfo}); the
	 * agent answers with its protocol version, capabilities and authentication methods, and
	 * {@link #getAgentCapabilities()} returns those capabilities from then on. An answer with a
	 * protocol version this SDK does not speak fails the call with
	 * {@link com.agentclientprotocol.sdk.error.AcpVersionException} and closes the connection, as
	 * ACP says a client should; nothing of that answer is kept.
	 *
	 * <p>The builder is the only place the client's capabilities are set, so what the client
	 * advertises is also what its handlers honour (an elicitation mode it did not advertise is
	 * refused). Without {@code clientCapabilities(...)} the client advertises what its handlers
	 * serve, and {@code new ClientCapabilities()} (no file system, no terminal) when it has none.
	 * @return a {@code Mono} emitting the agent's answer
	 * @see AcpSchema#METHOD_INITIALIZE
	 * @see #initialize(int, Map)
	 */
	public Mono<AcpSchema.InitializeResponse> initialize() {
		return initialize(AcpSchema.LATEST_PROTOCOL_VERSION, null);
	}

	/**
	 * Initializes the connection like {@link #initialize()}, with a chosen protocol version and
	 * {@code _meta}. The capabilities and client info still come from the builder; this overload
	 * exists for {@code _meta} and for testing version negotiation, not for advertising
	 * capabilities.
	 * @param protocolVersion the protocol version to announce; this SDK speaks
	 * {@value AcpSchema#LATEST_PROTOCOL_VERSION}
	 * @param meta the request's {@code _meta}, or {@code null}
	 * @return a {@code Mono} emitting the agent's answer
	 * @see #initialize()
	 */
	public Mono<AcpSchema.InitializeResponse> initialize(int protocolVersion, @Nullable Map<String, Object> meta) {
		AcpSchema.InitializeRequest initializeRequest = new AcpSchema.InitializeRequest(protocolVersion,
				this.clientCapabilities, this.clientInfo, meta);
		logger.debug("Initializing ACP client with protocol version: {}", protocolVersion);
		return Mono.fromRunnable(() -> advertisedCapabilities.set(this.clientCapabilities))
			.then(Mono.defer(
					() -> session.sendRequest(AcpSchema.METHOD_INITIALIZE, initializeRequest, INITIALIZE_RESPONSE_TYPE_REF)))
			.flatMap(response -> {
				// ACP v1, initialization, Version Negotiation: an answer with a version this client
				// does not speak closes the connection; nothing of the answer is kept.
				Integer answered = response.protocolVersion();
				if (answered == null || answered != AcpSchema.LATEST_PROTOCOL_VERSION) {
					int agentVersion = (answered != null) ? answered : -1;
					logger.warn("The agent answered initialize with protocol version {}; this client speaks {}. "
							+ "Closing the connection.", agentVersion, AcpSchema.LATEST_PROTOCOL_VERSION);
					return closeGracefully().onErrorComplete()
						.then(Mono.error(new AcpVersionException(agentVersion, AcpSchema.LATEST_PROTOCOL_VERSION)));
				}
				// Store the negotiated agent capabilities
				NegotiatedCapabilities caps = NegotiatedCapabilities.fromAgent(response.agentCapabilities());
				agentCapabilities.set(caps);
				authMethods.set((response.authMethods() != null) ? Collections.unmodifiableList(new ArrayList<>(response.authMethods()))
						: Collections.<AcpSchema.AuthMethod>emptyList());
				logger.debug("Negotiated agent capabilities: {}", caps);
				return Mono.just(response);
			});
	}

	/**
	 * Returns the agent's capabilities from its {@code initialize} answer. Check them before calls
	 * that need them, for example {@code supportsLoadSession()} before {@link #loadSession} or
	 * {@code supportsLogout()} before {@link #logout}: a call the agent did not advertise
	 * fails with {@link com.agentclientprotocol.sdk.error.AcpCapabilityException} without being
	 * sent.
	 * @return the agent's capabilities, or {@code null} before an {@code initialize} answer arrived
	 */
	public @Nullable NegotiatedCapabilities getAgentCapabilities() {
		return agentCapabilities.get();
	}

	// --------------------------
	// Authentication
	// --------------------------

	/**
	 * Logs in with one of the authentication methods the agent listed in its {@code initialize}
	 * answer ({@code authenticate}). Needed only for an agent that requires it; such an agent
	 * answers other requests with {@code -32000} (authentication required) until then.
	 *
	 * <p>Pass the ID of an {@link AcpSchema.AuthMethodAgent}. Do not pass an
	 * {@link AcpSchema.AuthMethodTerminal}: for that one the client runs the agent program itself,
	 * in a terminal, outside this connection. Passing the ID of a terminal method the agent listed
	 * fails with {@link IllegalArgumentException} without sending anything.
	 * @param request the ID of the chosen authentication method
	 * @return a {@code Mono} emitting the agent's answer
	 * @see AcpSchema#METHOD_AUTHENTICATE
	 */
	public Mono<AcpSchema.AuthenticateResponse> authenticate(AcpSchema.AuthenticateRequest request) {
		Assert.notNull(request, "Authenticate request must not be null");
		logger.debug("Authenticating with method: {}", request.methodId());
		return afterInitialize(AcpSchema.METHOD_AUTHENTICATE, AcpAsyncClient::initializedOnly, () -> {
			// ACP v1, authentication: "Clients MUST NOT pass a terminal method"
			for (AcpSchema.AuthMethod method : authMethods.get()) {
				if (method instanceof AcpSchema.AuthMethodTerminal
						&& ((AcpSchema.AuthMethodTerminal) method).id().equals(request.methodId())) {
					return Mono.error(new IllegalArgumentException("Authentication method '" + request.methodId()
							+ "' is a terminal method: the client runs the agent program in a terminal for it and "
							+ "must not send authenticate (ACP v1, authentication)"));
				}
			}
			return session.sendRequest(AcpSchema.METHOD_AUTHENTICATE, request, AUTHENTICATE_RESPONSE_TYPE_REF);
		});
	}

	/**
	 * Logs out of the agent ({@code logout}), ending the authenticated state; afterwards the client
	 * must authenticate again where the agent requires it. Only an agent that advertises
	 * {@code auth.logout} supports it: check
	 * {@link com.agentclientprotocol.sdk.capabilities.NegotiatedCapabilities#supportsLogout()}
	 * first: otherwise the call fails with
	 * {@link com.agentclientprotocol.sdk.error.AcpCapabilityException} without being sent.
	 * @param request the logout request
	 * @return a {@code Mono} emitting the agent's answer
	 * @see AcpSchema#METHOD_LOGOUT
	 */
	public Mono<AcpSchema.LogoutResponse> logout(AcpSchema.LogoutRequest request) {
		Assert.notNull(request, "Logout request must not be null");
		logger.debug("Logging out");
		return afterInitialize(AcpSchema.METHOD_LOGOUT, NegotiatedCapabilities::requireLogout,
				() -> session.sendRequest(AcpSchema.METHOD_LOGOUT, request, LOGOUT_RESPONSE_TYPE_REF));
	}

	// --------------------------
	// Session Management
	// --------------------------

	/**
	 * Creates an ACP session ({@code session/new}) for a working directory, with the MCP servers
	 * the agent should connect to. The answer carries the session ID every later call for the
	 * session uses, and optionally the session's modes and config options. A request that names
	 * additional directories fails with
	 * {@link com.agentclientprotocol.sdk.error.AcpCapabilityException} without being sent unless
	 * the agent advertises {@code sessionCapabilities.additionalDirectories}; so do
	 * {@link #loadSession}, {@link #resumeSession} and {@link #forkSession}. They also fail with
	 * {@link IllegalArgumentException}, without being sent, when the working directory or an
	 * additional directory is not an absolute path, POSIX ({@code /…}) or Windows ({@code C:\…},
	 * {@code \\server\share…}); the form is checked, not the client's own file system.
	 * @param request the working directory, an absolute path, and the MCP servers
	 * @return a {@code Mono} emitting the agent's answer, with the session ID
	 * @see AcpSchema#METHOD_SESSION_NEW
	 */
	public Mono<AcpSchema.NewSessionResponse> newSession(AcpSchema.NewSessionRequest request) {
		Assert.notNull(request, "New session request must not be null");
		logger.debug("Creating new session with cwd: {}", request.cwd());
		return afterInitialize(AcpSchema.METHOD_SESSION_NEW,
				withMcpServers(withDirectories(AcpAsyncClient::initializedOnly, request.additionalDirectories()), request.mcpServers()),
				() -> withAbsolutePaths(AcpSchema.METHOD_SESSION_NEW, request.cwd(), request.additionalDirectories(),
						() -> sendSessionSetup(AcpSchema.METHOD_SESSION_NEW, request, NEW_SESSION_RESPONSE_TYPE_REF)));
	}

	/**
	 * Reopens a session the agent kept ({@code session/load}). The agent replays the conversation
	 * as session updates, which reach the session update handlers before this call completes, then
	 * answers. Only an agent that advertises {@code loadSession} supports it; for any other the call
	 * fails with {@link com.agentclientprotocol.sdk.error.AcpCapabilityException} without being sent.
	 * @param request the session ID, the working directory and the MCP servers
	 * @return a {@code Mono} emitting the agent's answer once the history has been replayed
	 * @see AcpSchema#METHOD_SESSION_LOAD
	 */
	public Mono<AcpSchema.LoadSessionResponse> loadSession(AcpSchema.LoadSessionRequest request) {
		Assert.notNull(request, "Load session request must not be null");
		logger.debug("Loading session: {}", request.sessionId());
		return afterInitialize(AcpSchema.METHOD_SESSION_LOAD,
				withMcpServers(withDirectories(NegotiatedCapabilities::requireLoadSession, request.additionalDirectories()), request.mcpServers()),
				() -> withAbsolutePaths(AcpSchema.METHOD_SESSION_LOAD, request.cwd(), request.additionalDirectories(),
						() -> sendSessionSetup(AcpSchema.METHOD_SESSION_LOAD, request, LOAD_SESSION_RESPONSE_TYPE_REF)));
	}

	/**
	 * Switches a session to one of the modes the agent offered ({@code session/set_mode}). Modes
	 * may change how the agent works on prompts and what it asks permission for.
	 * @param request the session ID and the mode ID
	 * @return a {@code Mono} emitting the agent's answer
	 * @see AcpSchema#METHOD_SESSION_SET_MODE
	 */
	public Mono<AcpSchema.SetSessionModeResponse> setSessionMode(AcpSchema.SetSessionModeRequest request) {
		Assert.notNull(request, "Set session mode request must not be null");
		logger.debug("Setting session mode: {} for session: {}", request.modeId(), request.sessionId());
		return afterInitialize(AcpSchema.METHOD_SESSION_SET_MODE, AcpAsyncClient::initializedOnly,
				() -> session.sendRequest(AcpSchema.METHOD_SESSION_SET_MODE, request,
				SET_SESSION_MODE_RESPONSE_TYPE_REF));
	}

	/**
	 * Lists the sessions the agent knows ({@code session/list}), optionally only those of one
	 * working directory. The answer may be one page: pass its {@code nextCursor} in the next
	 * request to get the next page.
	 * @param request an optional working directory and an optional cursor
	 * @return a {@code Mono} emitting a page of sessions
	 * @see AcpSchema#METHOD_SESSION_LIST
	 */
	public Mono<AcpSchema.ListSessionsResponse> listSessions(AcpSchema.ListSessionsRequest request) {
		Assert.notNull(request, "List sessions request must not be null");
		logger.debug("Listing sessions");
		return afterInitialize(AcpSchema.METHOD_SESSION_LIST, NegotiatedCapabilities::requireListSessions,
				() -> session.sendRequest(AcpSchema.METHOD_SESSION_LIST, request,
				LIST_SESSIONS_RESPONSE_TYPE_REF));
	}

	/**
	 * Closes an active session ({@code session/close}): the agent stops its work as for
	 * {@code session/cancel}, then frees what the session holds.
	 * @param request the session ID
	 * @return a {@code Mono} emitting the agent's answer
	 * @see AcpSchema#METHOD_SESSION_CLOSE
	 */
	public Mono<AcpSchema.CloseSessionResponse> closeSession(AcpSchema.CloseSessionRequest request) {
		Assert.notNull(request, "Close session request must not be null");
		logger.debug("Closing session: {}", request.sessionId());
		return afterInitialize(AcpSchema.METHOD_SESSION_CLOSE, NegotiatedCapabilities::requireCloseSession,
				() -> session.sendRequest(AcpSchema.METHOD_SESSION_CLOSE, request,
				CLOSE_SESSION_RESPONSE_TYPE_REF));
	}

	/**
	 * Deletes a stored session ({@code session/delete}). Unlike {@link #closeSession}, which frees
	 * an active session, it removes the session from the agent's storage, so that it no longer
	 * appears in {@code session/list}. Only an agent that advertises
	 * {@code sessionCapabilities.delete} supports it; for any other the call fails with
	 * {@link com.agentclientprotocol.sdk.error.AcpCapabilityException} without being sent.
	 * @param request the session ID
	 * @return a {@code Mono} emitting the agent's answer
	 * @see AcpSchema#METHOD_SESSION_DELETE
	 */
	public Mono<AcpSchema.DeleteSessionResponse> deleteSession(AcpSchema.DeleteSessionRequest request) {
		Assert.notNull(request, "Delete session request must not be null");
		logger.debug("Deleting session: {}", request.sessionId());
		return afterInitialize(AcpSchema.METHOD_SESSION_DELETE, NegotiatedCapabilities::requireDeleteSession,
				() -> session.sendRequest(AcpSchema.METHOD_SESSION_DELETE, request,
				DELETE_SESSION_RESPONSE_TYPE_REF));
	}

	/**
	 * Reopens a session without replaying its history ({@code session/resume}), unlike
	 * {@link #loadSession}. Use it to reconnect to a session the agent still runs, or when the
	 * client keeps the history itself.
	 * @param request the session ID, the working directory and the MCP servers
	 * @return a {@code Mono} emitting the agent's answer
	 * @see AcpSchema#METHOD_SESSION_RESUME
	 */
	public Mono<AcpSchema.ResumeSessionResponse> resumeSession(
			AcpSchema.ResumeSessionRequest request) {
		Assert.notNull(request, "Resume session request must not be null");
		logger.debug("Resuming session: {}", request.sessionId());
		return afterInitialize(AcpSchema.METHOD_SESSION_RESUME,
				withMcpServers(withDirectories(NegotiatedCapabilities::requireResumeSession, request.additionalDirectories()), request.mcpServers()),
				() -> withAbsolutePaths(AcpSchema.METHOD_SESSION_RESUME, request.cwd(), request.additionalDirectories(),
						() -> sendSessionSetup(AcpSchema.METHOD_SESSION_RESUME, request,
								RESUME_SESSION_RESPONSE_TYPE_REF)));
	}

	/**
	 * Creates a new session branched from an existing one ({@code session/fork}).
	 * @param request the ID of the session to branch from and the working directory
	 * @return a {@code Mono} emitting the agent's answer, with the new session's ID
	 * @see AcpSchema#METHOD_SESSION_FORK
	 */
	@UnstableAcpApi
	public Mono<AcpSchema.ForkSessionResponse> forkSession(AcpSchema.ForkSessionRequest request) {
		Assert.notNull(request, "Fork session request must not be null");
		logger.debug("Forking session: {}", request.sessionId());
		return afterInitialize(AcpSchema.METHOD_SESSION_FORK,
				withMcpServers(withDirectories(NegotiatedCapabilities::requireForkSession, request.additionalDirectories()), request.mcpServers()),
				() -> withAbsolutePaths(AcpSchema.METHOD_SESSION_FORK, request.cwd(), request.additionalDirectories(),
						() -> sendSessionSetup(AcpSchema.METHOD_SESSION_FORK, request,
								FORK_SESSION_RESPONSE_TYPE_REF)));
	}

	/**
	 * Changes one of a session's config options ({@code session/set_config_option}); make the
	 * request with {@link AcpSchema.SetSessionConfigOptionRequest#select} or
	 * {@link AcpSchema.SetSessionConfigOptionRequest#bool}. The answer carries the full list of the
	 * session's options, which replaces the client's copy. Send a boolean option only to an agent
	 * that offered it.
	 * @param request the session ID, the option ID and the new value
	 * @return a {@code Mono} emitting the agent's answer, with all of the session's options
	 * @see AcpSchema#METHOD_SESSION_SET_CONFIG_OPTION
	 */
	public Mono<AcpSchema.SetSessionConfigOptionResponse> setSessionConfigOption(
			AcpSchema.SetSessionConfigOptionRequest request) {
		Assert.notNull(request, "Set config option request must not be null");
		logger.debug("Setting config option {} for session: {}", request.configId(), request.sessionId());
		return afterInitialize(AcpSchema.METHOD_SESSION_SET_CONFIG_OPTION, AcpAsyncClient::initializedOnly,
				() -> session.sendRequest(AcpSchema.METHOD_SESSION_SET_CONFIG_OPTION, request,
				SET_SESSION_CONFIG_OPTION_RESPONSE_TYPE_REF));
	}

	// --------------------------
	// Provider Configuration (UNSTABLE)
	// --------------------------

	/**
	 * Lists the providers the agent can route to ({@code providers/list}). Only an agent that
	 * advertises {@code providers} supports it.
	 * @param request the list request
	 * @return a {@code Mono} emitting the providers
	 * @see AcpSchema#METHOD_PROVIDERS_LIST
	 */
	@UnstableAcpApi
	public Mono<AcpSchema.ListProvidersResponse> listProviders(AcpSchema.ListProvidersRequest request) {
		Assert.notNull(request, "List providers request must not be null");
		logger.debug("Listing providers");
		return afterInitialize(AcpSchema.METHOD_PROVIDERS_LIST, NegotiatedCapabilities::requireProviders,
				() -> session.sendRequest(AcpSchema.METHOD_PROVIDERS_LIST, request, LIST_PROVIDERS_RESPONSE_TYPE_REF));
	}

	/**
	 * Configures how the agent reaches a provider: protocol, base URL and headers
	 * ({@code providers/set}).
	 * @param request the provider ID and its routing
	 * @return a {@code Mono} emitting the agent's answer
	 * @see AcpSchema#METHOD_PROVIDERS_SET
	 */
	@UnstableAcpApi
	public Mono<AcpSchema.SetProviderResponse> setProvider(AcpSchema.SetProviderRequest request) {
		Assert.notNull(request, "Set provider request must not be null");
		logger.debug("Setting provider: {}", request.providerId());
		return afterInitialize(AcpSchema.METHOD_PROVIDERS_SET, NegotiatedCapabilities::requireProviders,
				() -> session.sendRequest(AcpSchema.METHOD_PROVIDERS_SET, request, SET_PROVIDER_RESPONSE_TYPE_REF));
	}

	/**
	 * Disables a provider by ID ({@code providers/disable}).
	 * @param request the provider ID
	 * @return a {@code Mono} emitting the agent's answer
	 * @see AcpSchema#METHOD_PROVIDERS_DISABLE
	 */
	@UnstableAcpApi
	public Mono<AcpSchema.DisableProviderResponse> disableProvider(AcpSchema.DisableProviderRequest request) {
		Assert.notNull(request, "Disable provider request must not be null");
		logger.debug("Disabling provider: {}", request.providerId());
		return afterInitialize(AcpSchema.METHOD_PROVIDERS_DISABLE, NegotiatedCapabilities::requireProviders,
				() -> session.sendRequest(AcpSchema.METHOD_PROVIDERS_DISABLE, request, DISABLE_PROVIDER_RESPONSE_TYPE_REF));
	}

	// --------------------------
	// Prompt Interaction
	// --------------------------

	/**
	 * Sends a prompt to a session ({@code session/prompt}) and returns the agent's answer at the
	 * end of the turn, with the stop reason. Meanwhile the agent streams the turn as
	 * {@code session/update} notifications to the session update handlers. A session takes one
	 * prompt at a time: a Java agent answers a second prompt sent before the first is answered with
	 * {@code -32600}.
	 *
	 * <p>The answer is delivered only once the session update handlers have finished with every
	 * notification the agent sent before it, so what they collected for the turn is complete when
	 * the stop reason arrives. A slow update handler delays the answer, and the wait counts against the
	 * prompt timeout, if one is set. The one exception: an update handler that was already running when
	 * the prompt was sent, and is still running when its answer arrives, is not waited for, since
	 * it may be the one waiting for the prompt. An update handler must therefore not wait for this prompt
	 * to complete.
	 *
	 * <p>A prompt is not bound by the builder's {@code requestTimeout}: by default it waits for the
	 * end of the turn however long that takes. Set {@link AcpClient.AsyncSpec#promptTimeout} to
	 * bound it; when that passes, the call fails with a
	 * {@link java.util.concurrent.TimeoutException} and the client sends {@code $/cancel_request},
	 * which makes a Java agent cancel the turn. Disposing the returned {@code Mono} does the same
	 * at any time.
	 * @param request the session ID and the prompt's content blocks
	 * @return a {@code Mono} emitting the agent's answer, with the stop reason
	 * @see AcpSchema#METHOD_SESSION_PROMPT
	 */
	public Mono<AcpSchema.PromptResponse> prompt(AcpSchema.PromptRequest request) {
		Assert.notNull(request, "Prompt request must not be null");
		logger.debug("Sending prompt to session: {}", request.sessionId());
		return afterInitialize(AcpSchema.METHOD_SESSION_PROMPT,
				withPromptContent(AcpAsyncClient::initializedOnly, request.prompt()), () -> {
			if (session instanceof AcpClientSession) {
				AcpClientSession clientSession = (AcpClientSession) session;
				return clientSession.sendRequest(AcpSchema.METHOD_SESSION_PROMPT, request,
						PROMPT_RESPONSE_TYPE_REF, this.promptTimeout);
			}
			return session.sendRequest(AcpSchema.METHOD_SESSION_PROMPT, request, PROMPT_RESPONSE_TYPE_REF);
		});
	}

	/**
	 * Sends a session setup request with the builder's {@code sessionSetupTimeout} when it is set,
	 * else with the request timeout.
	 */
	private <T> Mono<T> sendSessionSetup(String method, Object request, TypeRef<T> responseType) {
		Duration timeout = this.sessionSetupTimeout;
		if (timeout != null && session instanceof AcpClientSession) {
			return ((AcpClientSession) session).sendRequest(method, request, responseType,
					timeout.isZero() ? null : timeout);
		}
		return session.sendRequest(method, request, responseType);
	}

	/**
	 * Returns who a call sent now from this thread would be sent for, with no Reactor context: the
	 * identity this thread runs for ({@link AcpIdentityContext#current()}), or else the one the
	 * client's {@link AcpIdentityCapture} reads from this thread, as a call does when it starts
	 * ({@link AcpIdentityContext#resolveOnThread}). Use it to remember the sender of a call that
	 * will be sent later from another thread, and send it then as that user, for example inside
	 * {@link AcpIdentityContext#runAs}; the turn queue (acp-turn-queue) does this for a prompt that
	 * waits for its turn. An identity a reactive call carries in its own Reactor context is not
	 * seen here.
	 * @return the identity, or null when a call sent now would carry none
	 */
	public @Nullable AcpIdentity currentIdentity() {
		return AcpIdentityContext.resolveOnThread(identityCapture());
	}

	private @Nullable AcpIdentityCapture identityCapture() {
		return (session instanceof AcpClientSession) ? ((AcpClientSession) session).identityCapture() : null;
	}

	/**
	 * Sends a prompt as {@link #prompt(AcpSchema.PromptRequest)} does, and stops its turn when
	 * {@code stop} is cancelled: the client then sends {@code session/cancel} for the prompt's
	 * session ({@link #cancel}), once, and keeps waiting for the agent's answer, which ACP requires
	 * to be stop reason {@code cancelled}. A Java agent answers it itself once its cancel grace
	 * period has passed. Cancelling {@code stop} after the answer has arrived sends nothing.
	 * Disposing the returned {@code Mono} still gives up on the prompt with
	 * {@code $/cancel_request}, as for the one-argument method.
	 *
	 * <pre>{@code
	 * CancellationSignal stop = new CancellationSignal();
	 * client.prompt(request, stop).subscribe(response -> show(response.stopReason()));
	 * // when the user presses Stop:
	 * stop.cancel();
	 * }</pre>
	 * @param request the session ID and the prompt's content blocks
	 * @param stop the signal that stops the turn
	 * @return a {@code Mono} emitting the agent's answer, with the stop reason
	 * @see CancellationSignal
	 */
	public Mono<AcpSchema.PromptResponse> prompt(AcpSchema.PromptRequest request, CancellationSignal stop) {
		Assert.notNull(request, "Prompt request must not be null");
		Assert.notNull(stop, "Cancellation signal must not be null");
		// Found once, when the call starts: the session/cancel a later stop sends, from whatever
		// thread, is the prompt's own and goes as the same user.
		AcpIdentityCapture capture = identityCapture();
		return Mono.deferContextual(ctx -> AcpIdentityContext.resolve(ctx, capture)
			.map(Optional::of)
			.defaultIfEmpty(Optional.empty()))
			.flatMap(identity -> promptUntilStopped(request, stop)
				.contextWrite(context -> AcpIdentityContext.put(context, identity.orElse(null))));
	}

	private Mono<AcpSchema.PromptResponse> promptUntilStopped(AcpSchema.PromptRequest request, CancellationSignal stop) {
		return Mono.create(sink -> {
			// Set before the answer is passed on: the caller may cancel the signal as soon as it has
			// the answer, even before the signal is watched below, and that must send nothing.
			AtomicBoolean answered = new AtomicBoolean();
			Disposable.Swap cancel = Disposables.swap();
			// The prompt is subscribed first, so its request is handed to the transport before
			// a session/cancel the signal triggers.
			Disposable prompt = prompt(request).contextWrite(sink.contextView()).subscribe(response -> {
				answered.set(true);
				cancel.dispose();
				sink.success(response);
			}, error -> {
				answered.set(true);
				cancel.dispose();
				sink.error(error);
			}, () -> {
				answered.set(true);
				cancel.dispose();
				sink.success();
			});
			cancel.update(stop.whenCancelled()
				.then(Mono.defer(() -> answered.get() ? Mono.<Void>empty()
						: cancel(new AcpSchema.CancelNotification(request.sessionId()))))
				.contextWrite(sink.contextView())
				.subscribe(v -> {
				}, error -> logger.debug("No session/cancel sent for session {}: {}", request.sessionId(),
						error.getMessage())));
			sink.onDispose(() -> {
				cancel.dispose();
				prompt.dispose();
			});
		});
	}

	/**
	 * Asks the agent to stop a session's prompt turn ({@code session/cancel}). It is a
	 * notification: the agent does not answer it.
	 *
	 * <p>The cancel does not end the turn. The agent may still send {@code session/update}s, which
	 * reach the session update handlers as usual, and then answers the pending prompt with stop
	 * reason {@code cancelled}. Send the next prompt on the session once that answer has arrived:
	 * until then the agent refuses it (ACP v1, prompt turn, Cancellation).
	 *
	 * <p>The client also answers every {@code session/request_permission} request of the session it
	 * is still handling with the {@code cancelled} outcome, as ACP requires, and stops its
	 * permission handler. It does so only once the transport has taken the notification, so the
	 * agent receives {@code session/cancel} before those answers: an agent that resumes on an
	 * answer already knows its turn was cancelled and ends it {@code cancelled}. If the
	 * notification cannot be sent, the requests are answered all the same, and the returned
	 * {@code Mono} fails.
	 * @param notification the session ID
	 * @return a {@code Mono} that completes when the notification has been handed to the transport
	 * and the pending permission requests have been answered
	 * @see AcpSchema#METHOD_SESSION_CANCEL
	 */
	public Mono<Void> cancel(AcpSchema.CancelNotification notification) {
		Assert.notNull(notification, "Cancel notification must not be null");
		logger.debug("Canceling operations for session: {}", notification.sessionId());
		return afterInitialize(AcpSchema.METHOD_SESSION_CANCEL, AcpAsyncClient::initializedOnly,
				// The notification first: every transport writes what it was handed in order (stdio and
				// WebSocket queue it on one outbound stream, in-memory delivers it in order, Streamable
				// HTTP completes once the server has accepted the POST), so answers sent after this
				// completes reach the agent after session/cancel.
				() -> session.sendNotification(AcpSchema.METHOD_SESSION_CANCEL, notification)
					.doOnTerminate(() -> answerPendingPermissions(notification.sessionId())));
	}

	/**
	 * ACP v1, prompt turn, Cancellation: "The Client MUST respond to all pending
	 * session/request_permission requests with the cancelled outcome."
	 */
	private void answerPendingPermissions(String sessionId) {
		if (session instanceof AcpClientSession) {
			AcpClientSession clientSession = (AcpClientSession) session;
			int answered = clientSession.cancelPermissionRequests(sessionId);
			if (answered > 0) {
				logger.debug("Answered {} pending permission request(s) of session {} with cancelled", answered,
						sessionId);
			}
		}
	}

	// --------------------------
	// Extension Methods
	// --------------------------

	/**
	 * Sends a custom extension request ({@code _}-prefixed method name, ACP v1 Extensibility) to
	 * the agent and reads its result as the given type. An agent that does not handle the method
	 * answers "Method not found" ({@code -32601}), which fails the {@code Mono} with
	 * {@link com.agentclientprotocol.sdk.spec.AcpError}. The SDK checks no capability for extension
	 * methods: agents advertise them in the {@code _meta} of their capabilities
	 * ({@link #getAgentCapabilities()}).
	 * @param <T> the result type
	 * @param method the method name, which must start with {@code _}
	 * @param params the params, any value the JSON mapper can write
	 * @param resultType the type the result is read as
	 * @return a {@code Mono} emitting the result, or completing empty when the agent answers
	 * {@code "result": null}
	 * @throws IllegalArgumentException if the method name does not start with {@code _}
	 */
	public <T> Mono<T> sendExtRequest(String method, Object params, TypeRef<T> resultType) {
		ExtensionMethods.requireExtension(method);
		Assert.notNull(params, "Params must not be null");
		Assert.notNull(resultType, "Result type must not be null");
		// Extension methods are outside ACP's lifecycle: the peer decides whether it needs
		// initialize first.
		return session.sendRequest(method, params, resultType);
	}

	/**
	 * Sends a custom extension request to the agent and returns its result as the raw JSON value: a
	 * {@code Map}, {@code List}, {@code String}, {@code Number} or {@code Boolean}.
	 * @param method the method name, which must start with {@code _}
	 * @param params the params, any value the JSON mapper can write
	 * @return a {@code Mono} emitting the result, or completing empty when the agent answers
	 * {@code "result": null}
	 * @throws IllegalArgumentException if the method name does not start with {@code _}
	 * @see #sendExtRequest(String, Object, TypeRef)
	 */
	public Mono<Object> sendExtRequest(String method, Object params) {
		return sendExtRequest(method, params, RAW_RESULT_TYPE_REF);
	}

	/**
	 * Sends a custom extension notification ({@code _}-prefixed method name) to the agent. An agent
	 * without a handler for it ignores it.
	 * @param method the method name, which must start with {@code _}
	 * @param params the params, any value the JSON mapper can write
	 * @return a {@code Mono} that completes when the notification has been handed to the transport
	 * @throws IllegalArgumentException if the method name does not start with {@code _}
	 */
	public Mono<Void> sendExtNotification(String method, Object params) {
		ExtensionMethods.requireExtension(method);
		Assert.notNull(params, "Params must not be null");
		// Extension methods are outside ACP's lifecycle: the peer decides whether it needs
		// initialize first.
		return session.sendNotification(method, params);
	}

	// --------------------------
	// Order and capabilities
	// --------------------------

	/**
	 * Sends a session call only when its working directory and additional directories are
	 * absolute paths (ACP v1, session setup); otherwise fails with
	 * {@link IllegalArgumentException} without sending it.
	 */
	private static <T> Mono<T> withAbsolutePaths(String method, String cwd, @Nullable List<String> additionalDirectories,
			Supplier<Mono<T>> send) {
		IllegalArgumentException invalid = SessionPaths.check(method, cwd, additionalDirectories);
		return invalid != null ? Mono.error(invalid) : send.get();
	}

	/**
	 * A session call's requirement, plus {@code sessionCapabilities.additionalDirectories} when
	 * the request names additional directories: ACP lets a client send them only to an agent that
	 * advertises it. No list or an empty one needs nothing more.
	 */
	private static Consumer<NegotiatedCapabilities> withDirectories(Consumer<NegotiatedCapabilities> requirement,
			@Nullable List<String> additionalDirectories) {
		if (additionalDirectories == null || additionalDirectories.isEmpty()) {
			return requirement;
		}
		return requirement.andThen(NegotiatedCapabilities::requireAdditionalDirectories);
	}

	/**
	 * Adds the MCP transport capabilities the servers of a session call need: HTTP and SSE servers
	 * only to an agent that advertised them (ACP v1, session setup, "Checking Transport Support");
	 * stdio servers always.
	 */
	private static Consumer<NegotiatedCapabilities> withMcpServers(Consumer<NegotiatedCapabilities> requirement,
			@Nullable List<AcpSchema.McpServer> mcpServers) {
		if (mcpServers == null || mcpServers.isEmpty()) {
			return requirement;
		}
		Consumer<NegotiatedCapabilities> required = requirement;
		for (AcpSchema.McpServer server : mcpServers) {
			if (server instanceof AcpSchema.McpServerHttp) {
				required = required.andThen(NegotiatedCapabilities::requireMcpHttp);
			}
			else if (server instanceof AcpSchema.McpServerSse) {
				required = required.andThen(NegotiatedCapabilities::requireMcpSse);
			}
		}
		return required;
	}

	/**
	 * Adds the prompt capabilities a prompt's content needs: image, audio and embedded resource
	 * blocks only to an agent that advertised them (ACP v1, prompt turn, "Clients MUST restrict
	 * types of content according to the Prompt Capabilities"); text and resource links always.
	 */
	private static Consumer<NegotiatedCapabilities> withPromptContent(Consumer<NegotiatedCapabilities> requirement,
			@Nullable List<AcpSchema.ContentBlock> blocks) {
		if (blocks == null || blocks.isEmpty()) {
			return requirement;
		}
		Consumer<NegotiatedCapabilities> required = requirement;
		for (AcpSchema.ContentBlock block : blocks) {
			if (block instanceof AcpSchema.ImageContent) {
				required = required.andThen(NegotiatedCapabilities::requireImageContent);
			}
			else if (block instanceof AcpSchema.AudioContent) {
				required = required.andThen(NegotiatedCapabilities::requireAudioContent);
			}
			else if (block instanceof AcpSchema.Resource) {
				required = required.andThen(NegotiatedCapabilities::requireEmbeddedContext);
			}
		}
		return required;
	}

	/** No capability needed beyond an initialized connection. */
	private static void initializedOnly(NegotiatedCapabilities capabilities) {
		// any agent serves the call
	}

	/**
	 * Sends a call once the connection is initialized, checked when the call is subscribed:
	 * until the agent has answered {@code initialize} every ACP call but initialize fails with
	 * {@link IllegalStateException} (extension methods are not checked), and a call that needs a capability the agent did not
	 * advertise fails with {@link com.agentclientprotocol.sdk.error.AcpCapabilityException}.
	 * Neither sends anything.
	 */
	private <T> Mono<T> afterInitialize(String method, Consumer<NegotiatedCapabilities> requirement,
			Supplier<Mono<T>> send) {
		return Mono.defer(() -> {
			NegotiatedCapabilities capabilities = this.agentCapabilities.get();
			if (capabilities == null) {
				return Mono.error(new IllegalStateException("Call initialize() first: the agent has not answered "
						+ "initialize, so the client does not send " + method));
			}
			requirement.accept(capabilities);
			return send.get();
		});
	}

	// --------------------------
	// Lifecycle Management
	// --------------------------

	/**
	 * Closes the client without waiting for the agent: requests waiting for an answer fail, the
	 * agent's requests being handled are cancelled, session updates not yet handled are dropped,
	 * and the transport is closed. Closing the transport can still block the calling thread: a
	 * stdio transport stops the agent process and can take about seven seconds (see
	 * {@link com.agentclientprotocol.sdk.client.transport.StdioAcpClientTransport}).
	 */
	public void close() {
		logger.debug("Closing ACP client");
		session.close();
		transport.close();
	}

	/**
	 * Closes the client gracefully. Requests still waiting for an answer, a prompt included, fail
	 * at once, and the agent's requests being handled are cancelled and answered {@code -32800}.
	 * Session updates already received are still handed to the update handlers, waiting at most the
	 * request timeout, and then the transport closes gracefully. For a
	 * {@link com.agentclientprotocol.sdk.client.transport.StdioAcpClientTransport} that closes the
	 * agent's input first and gives the agent time to exit.
	 * @return a {@code Mono} that completes when the transport has closed
	 */
	public Mono<Void> closeGracefully() {
		logger.debug("Gracefully closing ACP client");
		return session.closeGracefully().then(transport.closeGracefully());
	}

}
