/*
 * Copyright 2025-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.agent.support.handler;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.concurrent.CompletionStage;

import com.agentclientprotocol.sdk.agent.support.invocation.AcpInvocationContext;
import com.agentclientprotocol.sdk.agent.support.invocation.AcpMethodParameter;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.agentclientprotocol.sdk.util.HandlerContexts;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

/**
 * Handles a value that a handler method returns later: a {@link Mono}, a {@link CompletionStage}
 * (such as a {@code CompletableFuture}) or another Reactive Streams {@link Publisher} of at most
 * one value. The runtime waits for the value on the handler's thread, and the value then means what
 * returning it directly means: the method's response, a prompt method's {@code String} (sent to the
 * client as an agent message chunk before the turn ends, as {@link StringToPromptResponseHandler}
 * does), or an extension request's result. It is one of the built-in {@link ReturnValueHandler}s
 * that {@link com.agentclientprotocol.sdk.agent.support.AcpAgentSupport AcpAgentSupport} registers
 * by default, so an application never creates or registers it: the method declares the return type.
 *
 * <p>An empty {@code Mono} or {@code Publisher}, or a stage that completes with {@code null},
 * produces no response, which for a request is answered with an internal error ({@code -32603}). A
 * {@code Publisher} that emits more than one value fails the call with an internal error too, and a
 * value that fails fails the call as an exception from the method would. Building the agent checks
 * the value type where it can read it: a {@code Mono<NewSessionResponse>} or a {@code Mono<Void>}
 * from a {@code @Prompt} method is rejected. The wait has no time limit of its own. For a prompt
 * method, once {@code session/cancel} was received the agent sends stop reason {@code cancelled},
 * whatever value or failure arrives. A {@code Mono} or {@code Publisher} is subscribed with the
 * Reactor context of the message the call is for: its identity
 * ({@code com.agentclientprotocol.sdk.identity.AcpIdentityContext}) and, with a framework adapter,
 * the framework's reactive security context, as an asynchronous agent's handler would see them.
 *
 * <p>There is one built-in return value handler for each kind of return value:
 * {@link DirectResponseHandler}, {@link StringToPromptResponseHandler}, {@link VoidHandler}, this
 * one and {@link ExtensionResultHandler}, asked in that order after any custom handler. They are
 * stateless and thread-safe.
 *
 * @author Mark Pollack
 */
public class AsyncValueHandler implements ReturnValueHandler {

	@Override
	public boolean supportsReturnType(AcpMethodParameter returnType) {
		Class<?> type = returnType.getParameterType();
		return Publisher.class.isAssignableFrom(type) || CompletionStage.class.isAssignableFrom(type);
	}

	@Override
	public @Nullable Object handleReturnValue(@Nullable Object returnValue, AcpMethodParameter returnType,
			AcpInvocationContext context) {
		if (returnValue == null) {
			return null;
		}
		Object value = await(returnValue);
		if (value instanceof String && AcpSchema.METHOD_SESSION_PROMPT.equals(context.getAcpMethod())) {
			String text = (String) value;
			return StringToPromptResponseHandler.endTurnWith(text, context);
		}
		return value;
	}

	/**
	 * Waits for the value with the Reactor context of the message the call is for, so the value's
	 * operators see its identity and the framework's reactive security context, which a fresh
	 * {@code block()} subscription would not carry.
	 */
	private static @Nullable Object await(Object async) {
		ContextView context = HandlerContexts.current();
		if (async instanceof CompletionStage<?>) {
			CompletionStage<?> stage = (CompletionStage<?>) async;
			return Mono.fromCompletionStage(stage).block();
		}
		if (async instanceof Mono<?>) {
			Mono<?> mono = (Mono<?>) async;
			return mono.contextWrite(context).block();
		}
		return Flux.from((Publisher<?>) async).singleOrEmpty().contextWrite(context).block();
	}

	/**
	 * Returns the value type of an async return type, such as {@code PromptResponse} for
	 * {@code Mono<PromptResponse>}.
	 * @param returnType a handler method's return type
	 * @return the first type argument when it is a class; {@code Object} otherwise, also for a raw
	 * type, a wildcard, a type variable or a parameterized argument such as {@code List<String>}
	 */
	public static Class<?> getValueType(AcpMethodParameter returnType) {
		Type genericType = returnType.getGenericType();
		if (genericType instanceof ParameterizedType) {
			ParameterizedType pt = (ParameterizedType) genericType;
			Type[] typeArgs = pt.getActualTypeArguments();
			if (typeArgs.length > 0 && typeArgs[0] instanceof Class<?>) {
				Class<?> c = (Class<?>) typeArgs[0];
				return c;
			}
		}
		return Object.class;
	}

}
