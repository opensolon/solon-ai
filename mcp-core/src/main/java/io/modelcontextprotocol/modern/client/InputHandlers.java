/*
 * Copyright 2026-2026 the original author or authors.
 */

package io.modelcontextprotocol.modern.client;

import io.modelcontextprotocol.modern.McpSchema.*;
import io.modelcontextprotocol.util.Assert;
import io.modelcontextprotocol.util.Utils;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The input handlers in effect for a call, one per kind of input. The capabilities a call
 * declares are derived from them, so a kind is declared exactly when it has a handler.
 *
 * @param <A> what a handler returns: a {@code Mono} of the answer for the asynchronous
 * client, the answer itself for the synchronous one
 */
final class InputHandlers<A> {

	private static final InputHandlers<?> NONE = new InputHandlers<>(null, null);

	@Nullable private final Function<ElicitFormRequest, ? extends A> formElicitation;

	@Nullable private final Function<ElicitUrlRequest, ? extends A> urlElicitation;

	private InputHandlers(@Nullable Function<ElicitFormRequest, ? extends A> formElicitation,
			@Nullable Function<ElicitUrlRequest, ? extends A> urlElicitation) {
		this.formElicitation = formElicitation;
		this.urlElicitation = urlElicitation;
	}

	@SuppressWarnings("unchecked")
	static <A> InputHandlers<A> none() {
		return (InputHandlers<A>) NONE;
	}

	InputHandlers<A> withFormElicitation(Function<ElicitFormRequest, ? extends A> handler) {
		Assert.notNull(handler, "handler must not be null");
		return new InputHandlers<>(handler, this.urlElicitation);
	}

	InputHandlers<A> withUrlElicitation(Function<ElicitUrlRequest, ? extends A> handler) {
		Assert.notNull(handler, "handler must not be null");
		return new InputHandlers<>(this.formElicitation, handler);
	}

	ClientCapabilities capabilities() {
		if (this.formElicitation == null && this.urlElicitation == null) {
			return ClientCapabilities.NONE;
		}
		return ClientCapabilities.builder()
			.elicitation(new ClientCapabilities.Elicitation(
					this.formElicitation != null ? new ClientCapabilities.Elicitation.Form() : null,
					this.urlElicitation != null ? new ClientCapabilities.Elicitation.Url() : null))
			.build();
	}

	/**
	 * Prepares one round of input requests: checks every request for a handler before any
	 * handler runs.
	 * @param method the method of the call, for errors
	 * @throws McpInputHandlerMissingException if a request has no handler
	 * @throws McpInvalidResultException if a request is {@code null}
	 */
	List<PendingInputRequest<A>> prepare(String method, Map<String, InputRequest> requests) {
		List<PendingInputRequest<A>> pending = new ArrayList<>(requests.size());
		requests.forEach((key, request) -> pending.add(prepare(method, key, request)));
		return pending;
	}

	private PendingInputRequest<A> prepare(String method, String key, @Nullable InputRequest request) {
		if (request == null) {
			throw new McpInvalidResultException(method, ResultType.INPUT_REQUIRED,
					"The input request '" + key + "' of " + method + " is null");
		}
		if (request instanceof ElicitInputRequest
				&& ((ElicitInputRequest) request).params() instanceof ElicitFormRequest
				&& this.formElicitation != null) {
			ElicitFormRequest form = (ElicitFormRequest) ((ElicitInputRequest) request).params();
			Function<ElicitFormRequest, ? extends A> handler = this.formElicitation;
			return new PendingInputRequest<>(key, request, false, () -> handler.apply(form));
		}
		if (request instanceof ElicitInputRequest && ((ElicitInputRequest) request).params() instanceof ElicitUrlRequest
				&& this.urlElicitation != null) {
			ElicitUrlRequest url = (ElicitUrlRequest) ((ElicitInputRequest) request).params();
			Function<ElicitUrlRequest, ? extends A> handler = this.urlElicitation;
			return new PendingInputRequest<>(key, request, true, () -> handler.apply(url));
		}
		throw new McpInputHandlerMissingException(key, request);
	}

	/**
	 * Responds to one round of input requests with asynchronous handlers. Every request
	 * is checked for a handler before any handler runs; then all handlers run
	 * concurrently, and the first failure cancels the others and fails the round.
	 * @param method the method of the call, for errors
	 */
	static Mono<HandlerResponses> respond(InputHandlers<Mono<?>> handlers, String method,
			Map<String, InputRequest> requests) {
		return Mono.defer(() -> {
			List<PendingInputRequest<Mono<?>>> pending = handlers.prepare(method, requests);
			return Flux.fromIterable(pending)
				.flatMap(p -> Mono.<Object>defer(() -> p.handler().get())
					.switchIfEmpty(Mono.error(() -> noResponse(p)))
					.map(response -> new AbstractMap.SimpleImmutableEntry<>(Objects.requireNonNull(p.key()), response)))
				.collectMap(Map.Entry::getKey, Map.Entry::getValue, LinkedHashMap::new)
				.map(responses -> responses(pending, responses));
		});
	}

	/**
	 * The error for a handler that completed without a response.
	 */
	static IllegalStateException noResponse(PendingInputRequest<?> pending) {
		return new IllegalStateException(
				"The " + pending.request.method() + " handler completed without a result for '" + pending.key + "'");
	}

	/**
	 * The responses of a round whose handlers all responded.
	 */
	static HandlerResponses responses(List<? extends PendingInputRequest<?>> pending, Map<String, Object> responses) {
		boolean acceptedUrlElicitation = false;
		for (PendingInputRequest<?> p : pending) {
			Object response = responses.get(p.key);
			if (p.url && response instanceof ElicitResult
					&& ((ElicitResult) response).action() == ElicitResult.Action.ACCEPT) {
				acceptedUrlElicitation = true;
			}
		}
		return new HandlerResponses(Utils.immutableCopy(responses), acceptedUrlElicitation);
	}

	/**
	 * The responses of one round's handlers, keyed like the input requests.
	 *
	 * @param acceptedUrlElicitation whether the user accepted a URL-mode elicitation,
	 * after which the server may hold the retry open until the user is done in the
	 * browser
	 */
	static final class HandlerResponses {

		/** No responses, for a round in which the server asked for nothing. */
		static final HandlerResponses NONE = new HandlerResponses(Collections.emptyMap(), false);

		private final Map<String, Object> responses;

		private final boolean acceptedUrlElicitation;

		HandlerResponses(Map<String, Object> responses, boolean acceptedUrlElicitation) {
			this.responses = responses;
			this.acceptedUrlElicitation = acceptedUrlElicitation;
		}

		Map<String, Object> responses() {
			return this.responses;
		}

		boolean acceptedUrlElicitation() {
			return this.acceptedUrlElicitation;
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (!(o instanceof HandlerResponses)) {
				return false;
			}
			HandlerResponses that = (HandlerResponses) o;
			return Objects.equals(this.responses, that.responses)
					&& this.acceptedUrlElicitation == that.acceptedUrlElicitation;
		}

		@Override
		public int hashCode() {
			return Objects.hash(this.responses, this.acceptedUrlElicitation);
		}

		@Override
		public String toString() {
			return "HandlerResponses[responses=" + this.responses + ", acceptedUrlElicitation="
					+ this.acceptedUrlElicitation + "]";
		}

	}

	/**
	 * One input request of a round, ready for its handler.
	 *
	 * @param handler calls the handler with the request
	 */
	static final class PendingInputRequest<A> {

		private final String key;

		private final InputRequest request;

		private final boolean url;

		private final Supplier<? extends A> handler;

		PendingInputRequest(String key, InputRequest request, boolean url, Supplier<? extends A> handler) {
			this.key = key;
			this.request = request;
			this.url = url;
			this.handler = handler;
		}

		String key() {
			return this.key;
		}

		InputRequest request() {
			return this.request;
		}

		boolean url() {
			return this.url;
		}

		Supplier<? extends A> handler() {
			return this.handler;
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (!(o instanceof PendingInputRequest)) {
				return false;
			}
			PendingInputRequest<?> that = (PendingInputRequest<?>) o;
			return Objects.equals(this.key, that.key) && Objects.equals(this.request, that.request)
					&& this.url == that.url && Objects.equals(this.handler, that.handler);
		}

		@Override
		public int hashCode() {
			return Objects.hash(this.key, this.request, this.url, this.handler);
		}

		@Override
		public String toString() {
			return "PendingInputRequest[key=" + this.key + ", request=" + this.request + ", url=" + this.url
					+ ", handler=" + this.handler + "]";
		}

	}

}
