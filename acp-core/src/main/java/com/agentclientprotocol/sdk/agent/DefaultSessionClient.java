/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.agent;

import java.util.Map;

import com.agentclientprotocol.sdk.identity.Attributed;
import com.agentclientprotocol.sdk.json.TypeRef;
import com.agentclientprotocol.sdk.spec.AcpCaller;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;

/**
 * The {@link SessionClient} of a {@link DefaultPromptContext}: each call is the agent's. The
 * requests that wait for a person, permission and elicitation, carry the turn's caller in their
 * {@code _meta} when they name none themselves; the others go as given.
 */
final class DefaultSessionClient implements SessionClient {

	private final AcpAsyncAgent agent;

	/** The caller of the prompt turn, from its request's {@code _meta}; null when it named none. */
	private final @Nullable AcpCaller caller;

	DefaultSessionClient(AcpAsyncAgent agent, @Nullable AcpCaller caller) {
		this.agent = agent;
		this.caller = caller;
	}

	/**
	 * The caller to add to an outgoing request that waits for a person: the turn's, unless the
	 * turn has none or the request's {@code _meta} already has an entry under the caller's key.
	 * @return the caller to add, or null to send the request as given
	 */
	private @Nullable AcpCaller callerToAdd(@Nullable Map<String, Object> meta) {
		return (meta != null && meta.containsKey(AcpCaller.META_KEY)) ? null : this.caller;
	}

	@Override
	public Mono<AcpSchema.ReadTextFileResponse> readTextFile(AcpSchema.ReadTextFileRequest request) {
		return agent.readTextFile(request);
	}

	@Override
	public Mono<AcpSchema.WriteTextFileResponse> writeTextFile(AcpSchema.WriteTextFileRequest request) {
		return agent.writeTextFile(request);
	}

	@Override
	public Mono<AcpSchema.RequestPermissionResponse> requestPermission(AcpSchema.RequestPermissionRequest request) {
		return agent.requestPermission(withTurnCaller(request));
	}

	@Override
	public Mono<Attributed<AcpSchema.RequestPermissionResponse>> requestPermissionAttributed(
			AcpSchema.RequestPermissionRequest request) {
		return agent.requestPermissionAttributed(withTurnCaller(request));
	}

	private AcpSchema.RequestPermissionRequest withTurnCaller(AcpSchema.RequestPermissionRequest request) {
		AcpCaller turnCaller = callerToAdd(request.meta());
		if (turnCaller == null) {
			return request;
		}
		return new AcpSchema.RequestPermissionRequest(request.sessionId(), request.toolCall(), request.options(),
				turnCaller.addToMeta(request.meta()));
	}

	@Override
	public Mono<AcpSchema.CreateTerminalResponse> createTerminal(AcpSchema.CreateTerminalRequest request) {
		return agent.createTerminal(request);
	}

	@Override
	public Mono<AcpSchema.TerminalOutputResponse> getTerminalOutput(AcpSchema.TerminalOutputRequest request) {
		return agent.getTerminalOutput(request);
	}

	@Override
	public Mono<AcpSchema.ReleaseTerminalResponse> releaseTerminal(AcpSchema.ReleaseTerminalRequest request) {
		return agent.releaseTerminal(request);
	}

	@Override
	public Mono<AcpSchema.WaitForTerminalExitResponse> waitForTerminalExit(AcpSchema.WaitForTerminalExitRequest request) {
		return agent.waitForTerminalExit(request);
	}

	@Override
	public Mono<AcpSchema.KillTerminalCommandResponse> killTerminal(AcpSchema.KillTerminalCommandRequest request) {
		return agent.killTerminal(request);
	}

	@Override
	public Mono<AcpSchema.CreateElicitationResponse> createElicitation(AcpSchema.CreateElicitationRequest request) {
		return agent.createElicitation(withTurnCaller(request));
	}

	@Override
	public Mono<Attributed<AcpSchema.CreateElicitationResponse>> createElicitationAttributed(
			AcpSchema.CreateElicitationRequest request) {
		return agent.createElicitationAttributed(withTurnCaller(request));
	}

	private AcpSchema.CreateElicitationRequest withTurnCaller(AcpSchema.CreateElicitationRequest request) {
		AcpCaller turnCaller = callerToAdd(request.meta());
		if (turnCaller == null) {
			return request;
		}
		return new AcpSchema.CreateElicitationRequest(request.sessionId(), request.toolCallId(), request.requestId(),
				request.message(), request.mode(), request.requestedSchema(), request.elicitationId(), request.url(),
				turnCaller.addToMeta(request.meta()));
	}

	@Override
	public Mono<Void> completeElicitation(AcpSchema.CompleteElicitationNotification notification) {
		return agent.completeElicitation(notification);
	}

	@Override
	public <T> Mono<T> sendExtRequest(String method, Object params, TypeRef<T> resultType) {
		return agent.sendExtRequest(method, params, resultType);
	}

	@Override
	public Mono<Object> sendExtRequest(String method, Object params) {
		return agent.sendExtRequest(method, params);
	}

	@Override
	public Mono<Void> sendExtNotification(String method, Object params) {
		return agent.sendExtNotification(method, params);
	}

}
