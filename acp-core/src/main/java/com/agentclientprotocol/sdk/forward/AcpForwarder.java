/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.forward;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.Arrays;

import com.agentclientprotocol.sdk.agent.PromptContext;
import com.agentclientprotocol.sdk.agent.SyncPromptContext;
import com.agentclientprotocol.sdk.client.AcpAsyncClient;
import com.agentclientprotocol.sdk.client.AcpSyncClient;
import com.agentclientprotocol.sdk.client.CancellationSignal;
import com.agentclientprotocol.sdk.identity.AcpIdentity;
import com.agentclientprotocol.sdk.identity.AcpIdentityContext;
import com.agentclientprotocol.sdk.spec.AcpCaller;
import com.agentclientprotocol.sdk.spec.AcpReply;
import com.agentclientprotocol.sdk.spec.AcpSchema.PermissionCancelled;
import com.agentclientprotocol.sdk.spec.AcpSchema.PromptRequest;
import com.agentclientprotocol.sdk.spec.AcpSchema.PromptResponse;
import com.agentclientprotocol.sdk.spec.AcpSchema.RequestPermissionRequest;
import com.agentclientprotocol.sdk.spec.AcpSchema.RequestPermissionResponse;
import com.agentclientprotocol.sdk.spec.AcpSchema.SessionNotification;
import com.agentclientprotocol.sdk.spec.SyncCalls;
import com.agentclientprotocol.sdk.util.Assert;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

/**
 * Forwards a downstream agent's prompt turn up through the current upstream prompt turn, for an
 * agent that is itself the ACP client of another agent: its prompt handler prompts the downstream
 * agent, and what the downstream agent sends during that turn (session updates such as message
 * chunks, tool calls and plans, and {@code session/request_permission}) reaches the upstream client
 * as part of the upstream turn. A client's handlers are fixed when it is built, but the upstream
 * prompt context changes with every turn; the forwarder supplies the handlers and, for the length of
 * each {@link #forward forward} call, binds the downstream session to the upstream turn.
 *
 * <pre>{@code
 * AcpForwarder forwarder = AcpForwarder.create();
 * AcpSyncClient downstream = AcpClient.sync(new StdioAcpClientTransport(parameters))
 *     .sessionUpdateHandler(forwarder.syncSessionUpdateHandler())
 *     .requestPermissionHandler(forwarder.syncRequestPermissionHandler())
 *     .build();
 * downstream.initialize();
 * String downstreamSession = downstream.newSession(new NewSessionRequest(cwd, List.of())).sessionId();
 *
 * AcpAgent.sync(transport)
 *     .promptHandler((request, context) -> forwarder.forward(context, downstream,
 *         new PromptRequest(downstreamSession, request.prompt())))
 *     .build();
 * }</pre>
 *
 * An annotated agent does the same from its {@code @Prompt} method, which takes the
 * {@code SyncPromptContext} as a parameter. The asynchronous pair is
 * {@link #sessionUpdateHandler()}, {@link #requestPermissionHandler()} and
 * {@link #forward(PromptContext, AcpAsyncClient, PromptRequest)}; a synchronous agent that holds
 * an asynchronous client calls {@code forward(context.async(), client, request).block()}.
 *
 * <p><b>During a forwarded turn.</b> Each session update of the downstream session goes to the
 * upstream client through {@link PromptContext#sendSessionUpdate}, in the order the downstream
 * agent sent them, as the upstream session's; the notification's own {@code _meta} is not carried.
 * The downstream client delivers the downstream answer only after its update handlers are done, so
 * every update of the turn has been forwarded when {@code forward} returns. A permission request
 * goes up through the upstream context's {@code client().requestPermission}, with the upstream
 * session ID, the same tool call and options, and its {@code _meta} less any caller entry, so that
 * the upstream context adds the upstream turn's caller ({@link PromptContext#getCaller()}): the
 * person the upstream turn is for, not whom the downstream agent named. The upstream answer goes
 * back to the downstream agent unchanged, with the caller of the person who answered in its
 * {@code _meta}. A {@code _meta} filter given to the {@link #builder() builder} changes the rest of
 * that {@code _meta} on its way.
 *
 * <p><b>Filtering {@code _meta}.</b> Going up, a downstream permission request carries only W3C
 * trace context ({@link #TRACE_CONTEXT_KEYS}) and the forwarder's caller entry by default: the
 * downstream agent, often a CLI, must not be able to put a key there that the upstream client
 * reads as the application's own, such as an approval. Going down, the {@code _meta} of the
 * prompt and of the upstream answer passes unchanged, apart from the caller entry. Give the
 * forwarder a filter for either direction to change that ({@link Builder#upstreamMeta},
 * {@link Builder#downstreamMeta}), for example
 * {@code AcpForwarder.builder().upstreamMeta(AcpForwarder.onlyKeys("traceparent", "myapp/tool")).build()}
 * or {@code downstreamMeta(AcpForwarder.withoutKeys("myapp/internal"))}.
 *
 * <p><b>The caller passed on.</b> {@code forward} sends the downstream prompt with the upstream
 * turn's caller added to its {@code _meta} ({@link AcpCaller#addToMeta}), unless the request
 * already names a caller or the upstream turn has none, so the downstream agent knows whom the
 * turn is for.
 *
 * <p><b>The user behind the turn.</b> The upstream turn's {@link AcpIdentity}
 * ({@link PromptContext#getIdentity()}) cannot cross into the downstream agent's process, which
 * runs with the credentials it was started with; choose the downstream client per user for that
 * (a CLI process, credentials and workspace of the user's own). Within the JVM it does go on:
 * {@code forward} sends the downstream prompt as the turn's user, so an in-process downstream agent
 * handles it as that user, and a downstream client that derives callers adds the user's caller.
 * The person who answered a forwarded permission request upstream is the answerer of the
 * downstream request too. An {@link Audit} given to {@link #create(Consumer, Audit)} hears of each
 * forwarded prompt and permission answer, with the identity and caller behind it.
 *
 * <p><b>Cancellation.</b> When the upstream turn is cancelled ({@link PromptContext#whenCancelled()}),
 * the downstream turn is stopped with {@code session/cancel}, and {@code forward} still returns
 * the downstream answer, normally stop reason {@code cancelled}, which the upstream handler can
 * return as its own. When the upstream SDK gives up on the handler (its cancel grace period, or a
 * {@code $/cancel_request}), it disposes the handler's {@code Mono}, and with it the downstream
 * prompt, which sends the downstream agent a {@code $/cancel_request}. A downstream permission
 * request still waiting for the upstream answer is answered {@code cancelled} by the downstream
 * client after it has sent {@code session/cancel}, so the downstream agent knows its turn was
 * cancelled when that answer resumes it.
 *
 * <p><b>Between turns.</b> A session update of a downstream session that no {@code forward} call
 * binds (the downstream agent sent it after its turn, outside any turn, or for a prompt sent
 * without the forwarder) has no upstream turn to go through. {@link #create()} drops it with a
 * DEBUG log; {@link #create(Consumer)} hands it to a callback instead, which may, for example, send
 * it with the upstream agent's {@code sendSessionUpdate} to the upstream session it maps to. A
 * permission request outside a forwarded turn has nobody to ask: it is answered with the
 * {@code cancelled} outcome and logged at WARN.
 *
 * <p>A forwarder keys its bindings by downstream session ID, so one forwarder serves any number of
 * upstream and downstream session pairs at once, from several threads; one downstream session
 * forwards one turn at a time, as ACP allows. Use one forwarder per downstream client, since
 * session IDs are unique only within one agent.
 *
 * @author Mark Pollack
 * @since 0.83.0
 */
public final class AcpForwarder {

	private static final Logger logger = LoggerFactory.getLogger(AcpForwarder.class);

	/** The upstream turn each forwarded downstream turn goes through, by downstream session ID. */
	private final Map<String, PromptContext> turns = new ConcurrentHashMap<>();

	/** What receives a session update of a downstream session no turn binds. */
	private final Consumer<SessionNotification> outOfTurnUpdates;

	/** Hears of each forwarded prompt and permission answer. */
	private final Audit audit;

	/** Filters the {@code _meta} of a permission request on its way up; null passes it unchanged. */
	private final @Nullable UnaryOperator<Map<String, Object>> upstreamMeta;

	/** Filters the {@code _meta} of a prompt or permission answer on its way down; null passes it unchanged. */
	private final @Nullable UnaryOperator<Map<String, Object>> downstreamMeta;

	private AcpForwarder(Consumer<SessionNotification> outOfTurnUpdates, Audit audit,
			@Nullable UnaryOperator<Map<String, Object>> upstreamMeta,
			@Nullable UnaryOperator<Map<String, Object>> downstreamMeta) {
		this.outOfTurnUpdates = outOfTurnUpdates;
		this.audit = audit;
		this.upstreamMeta = upstreamMeta;
		this.downstreamMeta = downstreamMeta;
	}

	/**
	 * Hears of what a forwarder passes between the two agents, for an audit log that ties a
	 * downstream agent's work (an agentic CLI's session) to the user it was done for. Called on the
	 * thread that forwards, before the prompt is sent and after the permission answer arrived; keep
	 * it quick. An exception it throws fails that forward.
	 */
	@FunctionalInterface
	public interface Audit {

		/** An audit that records nothing. */
		Audit NONE = event -> {
		};

		/**
		 * Records one forwarded prompt or permission answer.
		 * @param event what was forwarded, and for whom
		 */
		void forwarded(Event event);

	}

	/**
	 * One forwarded message.
	 */
	public static final class Event {
		private final Kind kind;
		private final String upstreamSessionId;
		private final String downstreamSessionId;
		private final @Nullable AcpIdentity identity;
		private final @Nullable AcpCaller caller;
		/**
		 * @param kind what was forwarded
		 * @param upstreamSessionId the upstream session the turn belongs to
		 * @param downstreamSessionId the downstream session it was forwarded to or from
		 * @param identity for {@link Kind#PROMPT}, the upstream turn's user; for
		 * {@link Kind#PERMISSION_ANSWER}, who answered upstream; null when there is none
		 * @param caller the upstream turn's caller, or null when it names none
		 */
		public Event(Kind kind,
				String upstreamSessionId,
				String downstreamSessionId,
				@Nullable AcpIdentity identity,
				@Nullable AcpCaller caller) {
			this.kind = kind;
			this.upstreamSessionId = upstreamSessionId;
			this.downstreamSessionId = downstreamSessionId;
			this.identity = identity;
			this.caller = caller;
		}
		public Kind kind() { return kind; }
		public String upstreamSessionId() { return upstreamSessionId; }
		public String downstreamSessionId() { return downstreamSessionId; }
		public @Nullable AcpIdentity identity() { return identity; }
		public @Nullable AcpCaller caller() { return caller; }

	}

	/** What a forwarder passed on. */
	public enum Kind {

		/** A prompt sent downstream for an upstream turn. */
		PROMPT,

		/** The upstream answer to a downstream permission request, sent back downstream. */
		PERMISSION_ANSWER

	}

	/**
	 * Creates a forwarder that drops session updates arriving outside a forwarded turn, with a
	 * DEBUG log.
	 * @return a new forwarder
	 */
	public static AcpForwarder create() {
		return builder().build();
	}

	private static void dropOutOfTurn(SessionNotification notification) {
		logger.debug("Dropped a {} update for downstream session {}: no upstream turn is being forwarded",
				notification.update().getClass().getSimpleName(), notification.sessionId());
	}

	/**
	 * Creates a forwarder that hands session updates arriving outside a forwarded turn to
	 * {@code outOfTurnUpdates}, on the downstream client's handler thread, in the order they
	 * arrive. An exception it throws fails the downstream client's handling of that update, which
	 * the client logs.
	 * @param outOfTurnUpdates what receives each such update, with its downstream session ID
	 * @return a new forwarder
	 */
	public static AcpForwarder create(Consumer<SessionNotification> outOfTurnUpdates) {
		return create(outOfTurnUpdates, Audit.NONE);
	}

	/**
	 * Creates a forwarder that hands session updates arriving outside a forwarded turn to
	 * {@code outOfTurnUpdates}, as {@link #create(Consumer)} does, and tells {@code audit} of each
	 * forwarded prompt and permission answer.
	 * @param outOfTurnUpdates what receives each update outside a turn
	 * @param audit what hears of each forwarded prompt and permission answer
	 * @return a new forwarder
	 */
	public static AcpForwarder create(Consumer<SessionNotification> outOfTurnUpdates, Audit audit) {
		return builder().outOfTurnUpdates(outOfTurnUpdates).audit(audit).build();
	}

	/**
	 * Returns a builder for a forwarder with any of the options {@link #create(Consumer, Audit)}
	 * takes, and filters for the {@code _meta} it passes on.
	 * @return a new builder
	 */
	public static Builder builder() {
		return new Builder();
	}

	/**
	 * Returns a {@code _meta} filter that removes the given keys and keeps every other entry, for
	 * {@link Builder#upstreamMeta} and {@link Builder#downstreamMeta}.
	 * @param keys the keys to remove
	 * @return the filter
	 */
	public static UnaryOperator<Map<String, Object>> withoutKeys(String... keys) {
		Assert.notNull(keys, "The keys must not be null");
		List<String> removed = Arrays.asList(keys);
		return meta -> {
			Map<String, Object> kept = new LinkedHashMap<>(meta);
			kept.keySet().removeAll(removed);
			return kept;
		};
	}

	/**
	 * The {@code _meta} keys a downstream permission request carries up by default: W3C trace
	 * context, the only root keys the ACP specification reserves.
	 */
	public static final List<String> TRACE_CONTEXT_KEYS =
			Collections
				.unmodifiableList(Arrays.asList("traceparent", "tracestate", "baggage"));

	/**
	 * Returns a {@code _meta} filter that keeps only the given keys, for
	 * {@link Builder#upstreamMeta} and {@link Builder#downstreamMeta}.
	 * @param keys the keys to keep
	 * @return the filter
	 */
	public static UnaryOperator<Map<String, Object>> onlyKeys(String... keys) {
		Assert.notNull(keys, "The keys must not be null");
		List<String> kept = Arrays.asList(keys);
		return meta -> {
			Map<String, Object> result = new LinkedHashMap<>(meta);
			result.keySet().retainAll(kept);
			return result;
		};
	}

	/**
	 * Builds an {@link AcpForwarder}. Every option has the default {@link #create()} uses.
	 */
	public static final class Builder {

		private Consumer<SessionNotification> outOfTurnUpdates = AcpForwarder::dropOutOfTurn;

		private Audit audit = Audit.NONE;

		private UnaryOperator<Map<String, Object>> upstreamMeta = onlyKeys(TRACE_CONTEXT_KEYS.toArray(new String[0]));

		private @Nullable UnaryOperator<Map<String, Object>> downstreamMeta;

		private Builder() {
		}

		/**
		 * Sets what receives a session update that arrives outside a forwarded turn, as
		 * {@link #create(Consumer)} describes. Default: dropped with a DEBUG log.
		 * @param outOfTurnUpdates what receives each such update
		 * @return this builder
		 */
		public Builder outOfTurnUpdates(Consumer<SessionNotification> outOfTurnUpdates) {
			Assert.notNull(outOfTurnUpdates, "The out-of-turn update handler must not be null");
			this.outOfTurnUpdates = outOfTurnUpdates;
			return this;
		}

		/**
		 * Sets what hears of each forwarded prompt and permission answer. Default:
		 * {@link Audit#NONE}.
		 * @param audit the audit
		 * @return this builder
		 */
		public Builder audit(Audit audit) {
			Assert.notNull(audit, "The audit must not be null");
			this.audit = audit;
			return this;
		}

		/**
		 * Sets the filter for the {@code _meta} of a downstream permission request on its way up
		 * to the upstream client. It is given the {@code _meta} without its caller entry, which
		 * the upstream turn's caller replaces in any case, and returns what goes up; an empty map
		 * sends none. It is called on the downstream client's handler thread; keep it quick. An
		 * exception it throws fails the forwarding of that request. Default: only W3C trace context
		 * ({@link #TRACE_CONTEXT_KEYS}), so a downstream agent cannot put a key into what goes up that
		 * the upstream client would read as the application's own; pass
		 * {@code UnaryOperator.identity()} to let everything through, or {@link AcpForwarder#onlyKeys}
		 * to allow more.
		 * @param filter the filter
		 * @return this builder
		 * @see AcpForwarder#withoutKeys
		 */
		public Builder upstreamMeta(UnaryOperator<Map<String, Object>> filter) {
			Assert.notNull(filter, "The upstream _meta filter must not be null");
			this.upstreamMeta = filter;
			return this;
		}

		/**
		 * Sets the filter for the {@code _meta} the forwarder passes down to the downstream agent:
		 * that of the prompt given to {@code forward}, and that of the upstream answer to a
		 * permission request. The caller entry is the forwarder's: the filter does not see it, and
		 * the entry goes down as the class describes whatever the filter returns. An empty map
		 * sends none. An exception it throws fails that forward or that answer. Default: unchanged.
		 * @param filter the filter
		 * @return this builder
		 * @see AcpForwarder#withoutKeys
		 */
		public Builder downstreamMeta(UnaryOperator<Map<String, Object>> filter) {
			Assert.notNull(filter, "The downstream _meta filter must not be null");
			this.downstreamMeta = filter;
			return this;
		}

		/**
		 * Builds the forwarder.
		 * @return a new forwarder
		 */
		public AcpForwarder build() {
			return new AcpForwarder(this.outOfTurnUpdates, this.audit, this.upstreamMeta, this.downstreamMeta);
		}

	}

	/**
	 * Returns the session update handler for an asynchronous downstream client's builder
	 * ({@code AcpClient.AsyncSpec#sessionUpdateHandler}).
	 * @return the handler
	 */
	public Function<SessionNotification, Mono<Void>> sessionUpdateHandler() {
		return this::forwardUpdate;
	}

	/**
	 * Returns the permission handler for an asynchronous downstream client's builder
	 * ({@code AcpClient.AsyncSpec#requestPermissionHandler}).
	 * @return the handler
	 */
	public Function<RequestPermissionRequest, Mono<RequestPermissionResponse>> requestPermissionHandler() {
		return this::forwardPermission;
	}

	/**
	 * Returns the session update handler for a synchronous downstream client's builder
	 * ({@code AcpClient.SyncSpec#sessionUpdateHandler}); it blocks the client's handler thread until
	 * the update has been handed to the upstream transport.
	 * @return the handler
	 */
	public Consumer<SessionNotification> syncSessionUpdateHandler() {
		return notification -> SyncCalls.block(forwardUpdate(notification));
	}

	/**
	 * Returns the permission handler for a synchronous downstream client's builder
	 * ({@code AcpClient.SyncSpec#requestPermissionHandler}); it blocks the client's handler thread
	 * until the upstream client has answered.
	 * @return the handler
	 */
	public Function<RequestPermissionRequest, RequestPermissionResponse> syncRequestPermissionHandler() {
		return request -> Objects.requireNonNull(SyncCalls.block(forwardPermission(request)),
				"The upstream client sent no answer");
	}

	/**
	 * Sends a prompt to the downstream agent and forwards its turn through the upstream turn
	 * {@code upstream}, as the class describes, until the downstream answer arrives. The prompt is
	 * sent when the returned {@code Mono} is subscribed, with the upstream turn's caller added to its
	 * {@code _meta} unless it names one.
	 * @param upstream the context of the upstream prompt turn
	 * @param downstream the downstream client, built with this forwarder's asynchronous handlers
	 * @param request the downstream prompt, for a downstream session ID
	 * @return a {@code Mono} emitting the downstream answer; it fails with
	 * {@link IllegalStateException} if a turn of the same downstream session is already being
	 * forwarded, and otherwise as {@link AcpAsyncClient#prompt} does
	 */
	public Mono<PromptResponse> forward(PromptContext upstream, AcpAsyncClient downstream, PromptRequest request) {
		Assert.notNull(upstream, "The upstream prompt context must not be null");
		Assert.notNull(downstream, "The downstream client must not be null");
		Assert.notNull(request, "The prompt request must not be null");
		return Mono.defer(() -> {
			bind(request.sessionId(), upstream);
			audit(Kind.PROMPT, upstream, request.sessionId(), upstream.getIdentity());
			CancellationSignal stop = new CancellationSignal();
			Disposable cancelling = upstream.whenCancelled().subscribe(null, null, stop::cancel);
			PromptRequest filtered = withCaller(downstreamFiltered(request), upstream.getCaller());
			return downstream.prompt(filtered, stop)
				.contextWrite(context -> asTurnUser(context, upstream))
				.doFinally(signal -> {
					cancelling.dispose();
					turns.remove(request.sessionId(), upstream);
				});
		});
	}

	/**
	 * Sends a prompt to the downstream agent and forwards its turn through the upstream turn
	 * {@code upstream}, as the class describes, blocking until the downstream answer arrives. The
	 * prompt carries the upstream turn's caller in its {@code _meta} unless it names one.
	 * @param upstream the context of the upstream prompt turn
	 * @param downstream the downstream client, built with this forwarder's synchronous handlers
	 * @param request the downstream prompt, for a downstream session ID
	 * @return the downstream answer
	 * @throws IllegalStateException if a turn of the same downstream session is already being
	 * forwarded; otherwise the call fails as {@link AcpSyncClient#prompt} does
	 */
	public PromptResponse forward(SyncPromptContext upstream, AcpSyncClient downstream, PromptRequest request) {
		Assert.notNull(upstream, "The upstream prompt context must not be null");
		Assert.notNull(downstream, "The downstream client must not be null");
		Assert.notNull(request, "The prompt request must not be null");
		PromptContext context = upstream.async();
		bind(request.sessionId(), context);
		CancellationSignal stop = new CancellationSignal();
		Disposable cancelling = context.whenCancelled().subscribe(null, null, stop::cancel);
		try {
			audit(Kind.PROMPT, context, request.sessionId(), context.getIdentity());
			PromptRequest withCaller = withCaller(downstreamFiltered(request), context.getCaller());
			return AcpIdentityContext.callAs(context.getIdentity(), () -> downstream.prompt(withCaller, stop));
		}
		catch (RuntimeException e) {
			throw e;
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
		finally {
			cancelling.dispose();
			turns.remove(request.sessionId(), context);
		}
	}

	private void bind(String downstreamSessionId, PromptContext upstream) {
		if (turns.putIfAbsent(downstreamSessionId, upstream) != null) {
			throw new IllegalStateException(
					"A turn of downstream session " + downstreamSessionId + " is already being forwarded");
		}
	}

	private Mono<Void> forwardUpdate(SessionNotification notification) {
		return Mono.defer(() -> {
			PromptContext upstream = turns.get(notification.sessionId());
			if (upstream == null) {
				return Mono.fromRunnable(() -> outOfTurnUpdates.accept(notification));
			}
			return upstream.sendSessionUpdate(notification.update());
		});
	}

	private Mono<RequestPermissionResponse> forwardPermission(RequestPermissionRequest request) {
		return Mono.defer(() -> {
			PromptContext upstream = turns.get(request.sessionId());
			if (upstream == null) {
				logger.warn("Answered a permission request of downstream session {} with cancelled: "
						+ "no upstream turn is being forwarded", request.sessionId());
				return Mono.just(new RequestPermissionResponse(new PermissionCancelled()));
			}
			return upstream.client()
				.requestPermissionAttributed(new RequestPermissionRequest(upstream.getSessionId(), request.toolCall(),
						request.options(), filtered(withoutCaller(request.meta()), this.upstreamMeta)))
				.flatMap(answer -> {
					audit(Kind.PERMISSION_ANSWER, upstream, request.sessionId(), answer.identity());
					// The upstream answerer answers the downstream request too.
					AcpReply<RequestPermissionResponse> reply = AcpReply.create();
					reply.complete(downstreamFiltered(answer.value()), answer.identity());
					return reply.asMono();
				});
		});
	}

	private void audit(Kind kind, PromptContext upstream, String downstreamSessionId,
			@Nullable AcpIdentity identity) {
		this.audit.forwarded(new Event(kind, upstream.getSessionId(), downstreamSessionId, identity,
				upstream.getCaller()));
	}

	/** The context of a downstream call, as the upstream turn's user unless it names one already. */
	private static Context asTurnUser(Context context, PromptContext upstream) {
		return AcpIdentityContext.read(context).isPresent() ? context
				: AcpIdentityContext.put(context, upstream.getIdentity());
	}

	/** The prompt with {@code caller} in its {@code _meta}, unless it names one or there is none. */
	private static PromptRequest withCaller(PromptRequest request, @Nullable AcpCaller caller) {
		Map<String, Object> meta = request.meta();
		if (caller == null || (meta != null && meta.containsKey(AcpCaller.META_KEY))) {
			return request;
		}
		return new PromptRequest(request.sessionId(), request.prompt(), caller.addToMeta(meta));
	}

	/** The prompt with its {@code _meta} through the downstream filter. */
	private PromptRequest downstreamFiltered(PromptRequest request) {
		if (this.downstreamMeta == null || request.meta() == null) {
			return request;
		}
		return new PromptRequest(request.sessionId(), request.prompt(), filtered(request.meta(), this.downstreamMeta));
	}

	/** The answer with its {@code _meta} through the downstream filter. */
	private RequestPermissionResponse downstreamFiltered(RequestPermissionResponse answer) {
		if (this.downstreamMeta == null || answer.meta() == null) {
			return answer;
		}
		return new RequestPermissionResponse(answer.outcome(), filtered(answer.meta(), this.downstreamMeta));
	}

	/**
	 * The {@code _meta} through {@code filter}, which sees it without the caller entry; the caller
	 * entry, if any, is kept as it was. Unchanged when there is no filter or no {@code _meta}; null
	 * when nothing is left.
	 */
	private static @Nullable Map<String, Object> filtered(@Nullable Map<String, Object> meta,
			@Nullable UnaryOperator<Map<String, Object>> filter) {
		if (meta == null || filter == null) {
			return meta;
		}
		Map<String, Object> rest = new LinkedHashMap<>(meta);
		Object caller = rest.remove(AcpCaller.META_KEY);
		Map<String, Object> kept = new LinkedHashMap<>(
				Objects.requireNonNull(filter.apply(Collections.unmodifiableMap(rest)), "A _meta filter returned null"));
		kept.remove(AcpCaller.META_KEY);
		if (caller != null) {
			kept.put(AcpCaller.META_KEY, caller);
		}
		return kept.isEmpty() ? null : kept;
	}

	/** The {@code _meta} without a caller entry; null when nothing else is left. */
	private static @Nullable Map<String, Object> withoutCaller(@Nullable Map<String, Object> meta) {
		if (meta == null || !meta.containsKey(AcpCaller.META_KEY)) {
			return meta;
		}
		Map<String, Object> rest = new LinkedHashMap<>(meta);
		rest.remove(AcpCaller.META_KEY);
		return rest.isEmpty() ? null : rest;
	}

}
