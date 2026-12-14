/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.spec;

import java.util.concurrent.atomic.AtomicReference;

import com.agentclientprotocol.sdk.identity.AcpIdentity;
import com.agentclientprotocol.sdk.identity.AcpIdentityCapture;
import com.agentclientprotocol.sdk.identity.AcpIdentityContext;
import com.agentclientprotocol.sdk.identity.Attributed;
import com.agentclientprotocol.sdk.util.Assert;
import com.agentclientprotocol.sdk.util.HandlerContexts;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * The client's answer to a request from the agent that someone answers later, on another thread,
 * with who answered attached: for a permission request or an elicitation that a person answers
 * through the application. The client's handler creates a reply and returns it ({@link #asMono()}
 * from an asynchronous handler, {@link #await()} from a synchronous one); the application completes
 * it where the person answers, typically in that person's own web request. The person's identity is
 * read there, on the thread that completes the reply, not on the SDK's handler thread, and travels
 * to the agent beside the response: the agent reads it with
 * {@code requestPermissionAttributed(..)}, apart from the identity of the turn that asked.
 *
 * <pre>{@code
 * // the client's permission handler: park the request until a person answers
 * .requestPermissionHandler(request -> {
 *     AcpReply<RequestPermissionResponse> reply = AcpReply.create();
 *     desk.park(request, reply);
 *     return reply.asMono();
 * })
 *
 * // alice's REST request, signed in through the application's security
 * desk.take(requestId).complete(new RequestPermissionResponse(new PermissionSelected("allow")));
 * }</pre>
 *
 * <p>{@link #complete(Object)} reads the answerer on the calling thread: the identity it runs for
 * ({@link AcpIdentityContext#current()}), or else the client's {@link AcpIdentityCapture}, so in an
 * application whose framework integration installed one it is the signed-in user of the request
 * that completes. Create the reply in the client's handler, as above, so it knows that capture. {@link #complete(Object, AcpIdentity)} names the answerer explicitly. The client
 * also adds the caller derived from the answerer to the response's {@code _meta}
 * ({@link AcpCaller#of(AcpIdentity)}) unless it names one. A reply the agent stops waiting for (it
 * timed out or the turn was cancelled) cancels the handler; completing it afterwards does nothing.
 *
 * <p>A reply completes once; later calls return false. It is thread-safe.
 *
 * @param <T> the answer's type, such as {@code RequestPermissionResponse}
 * @author Mark Pollack
 * @since 0.83.0
 */
public final class AcpReply<T> {

	private final Sinks.One<Attributed<T>> answer = Sinks.one();

	/** The client's capture, known once the session subscribed to the reply. */
	private final AtomicReference<@Nullable AcpIdentityCapture> capture = new AtomicReference<>();

	private AcpReply() {
	}

	/**
	 * Creates a reply that nobody has answered yet.
	 * @param <T> the answer's type
	 * @return the reply
	 */
	public static <T> AcpReply<T> create() {
		AcpReply<T> reply = new AcpReply<>();
		// Created in a client handler: the client's capture is known at once, so the answer can be
		// completed even before the handler returns the reply.
		AnswerSlot.in(HandlerContexts.current()).ifPresent(slot -> reply.capture.set(slot.capture()));
		return reply;
	}

	/**
	 * Returns the answer, for an asynchronous handler to return: it emits once the reply is
	 * completed, and records the answerer for the client session that subscribes to it.
	 * @return a {@code Mono} emitting the answer, or failing as {@link #fail} was told
	 */
	public Mono<T> asMono() {
		return Mono.deferContextual(ctx -> {
			AnswerSlot slot = AnswerSlot.in(ctx).orElse(null);
			if (slot != null) {
				this.capture.compareAndSet(null, slot.capture());
			}
			return this.answer.asMono().map(attributed -> {
				if (slot != null) {
					slot.answeredBy(attributed.identity());
				}
				return attributed.value();
			});
		});
	}

	/**
	 * Waits for the answer, for a synchronous handler to return: it blocks the handler's thread
	 * until the reply is completed, and records the answerer for the client session.
	 * @return the answer
	 * @throws java.util.concurrent.CancellationException if the handler was cancelled while it
	 * waited (the agent stopped waiting for the answer)
	 * @throws RuntimeException the failure {@link #fail} was given
	 */
	public T await() {
		T value = SyncCalls.block(asMono().contextWrite(HandlerContexts.current()));
		if (value == null) {
			throw new IllegalStateException("The reply completed without an answer");
		}
		return value;
	}

	/**
	 * Completes the reply with {@code value}, answered by the user the calling thread runs for:
	 * {@link AcpIdentityContext#current()}, or else the one the client's {@link AcpIdentityCapture}
	 * reads from this thread's security context, or no one.
	 * @param value the answer
	 * @return true if this call completed the reply; false if it was completed or failed before
	 */
	public boolean complete(T value) {
		AcpIdentity answerer = AcpIdentityContext.current();
		AcpIdentityCapture clientCapture = this.capture.get();
		if (answerer == null && clientCapture != null) {
			answerer = clientCapture.capture();
		}
		return complete(value, answerer);
	}

	/**
	 * Completes the reply with {@code value}, answered by {@code answerer}.
	 * @param value the answer
	 * @param answerer who answered, or null for no one
	 * @return true if this call completed the reply; false if it was completed or failed before
	 */
	public boolean complete(T value, @Nullable AcpIdentity answerer) {
		Assert.notNull(value, "The value must not be null");
		return this.answer.tryEmitValue(new Attributed<>(value, answerer)).isSuccess();
	}

	/**
	 * Fails the reply: the client answers the agent's request with an error, an
	 * {@code AcpProtocolException}'s own code, otherwise an internal error.
	 * @param error the failure
	 * @return true if this call ended the reply; false if it was completed or failed before
	 */
	public boolean fail(Throwable error) {
		Assert.notNull(error, "The error must not be null");
		return this.answer.tryEmitError(error).isSuccess();
	}

}
