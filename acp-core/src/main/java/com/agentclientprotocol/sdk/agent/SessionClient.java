/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.agent;

import com.agentclientprotocol.sdk.identity.Attributed;
import com.agentclientprotocol.sdk.json.TypeRef;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import reactor.core.publisher.Mono;

/**
 * The protocol layer of a prompt turn: the raw ACP requests an agent sends the client (files,
 * terminals, permission and elicitation), each taking the ACP request record and returning the
 * client's answer as a Reactor {@code Mono}. Get it from {@link PromptContext#client()}; the
 * context itself holds the convenience calls built on these ({@link PromptContext#readFile},
 * {@link PromptContext#askPermission}, {@link PromptContext#execute} and the rest), which fill in
 * the session ID for you. Use this one for what the convenience calls do not cover: a line range,
 * a permission request for a tool call the agent announced itself, a terminal the handler manages
 * step by step, an elicitation, or a custom extension method of the client's ({@link #sendExtRequest},
 * {@link #sendExtNotification}).
 *
 * <pre>{@code
 * context.client()
 *     .readTextFile(new AcpSchema.ReadTextFileRequest(context.getSessionId(), path, 10, 20))
 *     .map(AcpSchema.ReadTextFileResponse::content)
 * }</pre>
 *
 * <p>The calls are those of {@link AcpAsyncAgent}, with the same checks: once the client has
 * initialized, a call that needs a capability the client did not advertise (reading or writing
 * files, any terminal method, an elicitation mode) fails with
 * {@link com.agentclientprotocol.sdk.error.AcpCapabilityException} without being sent. An error
 * answer fails the {@code Mono} with {@link com.agentclientprotocol.sdk.spec.AcpError}, and no
 * answer within the agent's request timeout (for a permission or elicitation request, its
 * {@code userResponseTimeout} when set) with a {@link java.util.concurrent.TimeoutException}.
 * Nothing is sent until the {@code Mono} is subscribed, and a request still waiting when the SDK
 * cancels the prompt handler is cancelled with it. The requests carry their own session ID, which
 * should be the prompt's ({@link PromptContext#getSessionId()}).
 *
 * <p>Implementations: the SDK supplies it; implement this interface only for test doubles.
 *
 * @author Mark Pollack
 * @see PromptContext#client()
 * @see SyncSessionClient
 */
public interface SessionClient {

	/**
	 * Asks the client for the content of a text file ({@code fs/read_text_file}), including unsaved
	 * changes in its editor. The client must have advertised {@code fs.readTextFile}.
	 * @param request the session, an absolute path, and optionally a 1-based first line and a line
	 * limit
	 * @return a {@code Mono} emitting the file content; it fails with
	 * {@link com.agentclientprotocol.sdk.error.AcpCapabilityException} if the client did not
	 * advertise the capability
	 */
	Mono<AcpSchema.ReadTextFileResponse> readTextFile(AcpSchema.ReadTextFileRequest request);

	/**
	 * Asks the client to write a text file ({@code fs/write_text_file}); ACP requires the client to
	 * create the file if it does not exist. The client must have advertised
	 * {@code fs.writeTextFile}.
	 * @param request the session, an absolute path and the new content
	 * @return a {@code Mono} emitting the client's empty answer once the file is written; it fails
	 * with {@link com.agentclientprotocol.sdk.error.AcpCapabilityException} if the client did not
	 * advertise the capability
	 */
	Mono<AcpSchema.WriteTextFileResponse> writeTextFile(AcpSchema.WriteTextFileRequest request);

	/**
	 * Asks the client to let the user approve a tool call ({@code session/request_permission}). The
	 * request describes the tool call and the options to choose from; every client handles this
	 * request, so no capability is checked. During a prompt turn whose request named a caller
	 * ({@link com.agentclientprotocol.sdk.spec.AcpCaller}), the request is sent with that caller added
	 * to its {@code _meta}, unless it names one already; the response's {@code _meta} names whoever
	 * answered, as the client put it there.
	 * @param request the session, the tool call and the permission options
	 * @return a {@code Mono} emitting the user's choice: the selected option, or a cancelled
	 * outcome when the client cancelled the prompt turn
	 */
	Mono<AcpSchema.RequestPermissionResponse> requestPermission(AcpSchema.RequestPermissionRequest request);

	/**
	 * Asks the client to let the user approve a tool call, as {@link #requestPermission} does (with the
	 * turn's caller added), and
	 * emits the answer with who gave it: in process, the user whose application request completed
	 * the client's answer ({@code AcpReply}), who may be someone other than the user of the turn
	 * that asked. The interface's default attributes the answer to no one.
	 * @param request the session, the tool call and the permission options
	 * @return a {@code Mono} emitting the user's choice and who made it
	 */
	default Mono<Attributed<AcpSchema.RequestPermissionResponse>> requestPermissionAttributed(
			AcpSchema.RequestPermissionRequest request) {
		return requestPermission(request).map(response -> new Attributed<>(response, null));
	}

	/**
	 * Asks the client to collect input from the user, as {@link #createElicitation} does, and emits
	 * the answer with who gave it, as {@link #requestPermissionAttributed} does. The interface's
	 * default attributes the answer to no one.
	 * @param request the elicitation
	 * @return a {@code Mono} emitting the user's answer and who gave it
	 */
	default Mono<Attributed<AcpSchema.CreateElicitationResponse>> createElicitationAttributed(
			AcpSchema.CreateElicitationRequest request) {
		return createElicitation(request).map(response -> new Attributed<>(response, null));
	}

	/**
	 * Asks the client to start a command in a new terminal ({@code terminal/create}). The client
	 * must have advertised {@code terminal}. ACP requires the agent to release every terminal it
	 * creates with {@link #releaseTerminal}; {@link PromptContext#execute(Command)} does the whole
	 * sequence for you.
	 * @param request the session, the command, its arguments and optionally a working directory,
	 * environment variables and an output limit
	 * @return a {@code Mono} emitting the new terminal's ID; it fails with
	 * {@link com.agentclientprotocol.sdk.error.AcpCapabilityException} if the client did not
	 * advertise the capability
	 */
	Mono<AcpSchema.CreateTerminalResponse> createTerminal(AcpSchema.CreateTerminalRequest request);

	/**
	 * Asks the client for a terminal's output so far ({@code terminal/output}), without waiting for
	 * the command to end.
	 * @param request the session and the terminal ID
	 * @return a {@code Mono} emitting the output, whether it was truncated, and the exit status if
	 * the command has ended
	 */
	Mono<AcpSchema.TerminalOutputResponse> getTerminalOutput(AcpSchema.TerminalOutputRequest request);

	/**
	 * Asks the client to release a terminal ({@code terminal/release}), which kills its command if
	 * it is still running. The terminal ID is invalid afterwards.
	 * @param request the session and the terminal ID
	 * @return a {@code Mono} emitting the client's empty answer once the terminal is released
	 */
	Mono<AcpSchema.ReleaseTerminalResponse> releaseTerminal(AcpSchema.ReleaseTerminalRequest request);

	/**
	 * Asks the client to answer when a terminal's command has ended
	 * ({@code terminal/wait_for_exit}). The wait counts against the agent's request timeout, so a
	 * long command can fail it with a {@link java.util.concurrent.TimeoutException}.
	 * @param request the session and the terminal ID
	 * @return a {@code Mono} emitting the exit code or the signal that ended the command
	 */
	Mono<AcpSchema.WaitForTerminalExitResponse> waitForTerminalExit(AcpSchema.WaitForTerminalExitRequest request);

	/**
	 * Asks the client to kill a terminal's command ({@code terminal/kill}) without releasing the
	 * terminal: its output and exit status can still be read, and it must still be released.
	 * @param request the session and the terminal ID
	 * @return a {@code Mono} emitting the client's empty answer once the command is killed
	 */
	Mono<AcpSchema.KillTerminalCommandResponse> killTerminal(AcpSchema.KillTerminalCommandRequest request);

	/**
	 * Asks the client to collect structured input from the user ({@code elicitation/create}),
	 * either with a form built from a schema or by sending the user to a URL. The client must have
	 * advertised the request's mode in its elicitation capabilities. Like
	 * {@link #requestPermission}, it carries the prompt turn's caller in its {@code _meta} unless it
	 * names one already.
	 * @param request the elicitation, made with {@link AcpSchema.CreateElicitationRequest#form} or
	 * {@link AcpSchema.CreateElicitationRequest#url}
	 * @return a {@code Mono} emitting the user's answer: accept (with the form content), decline or
	 * cancel; it fails with {@link com.agentclientprotocol.sdk.error.AcpCapabilityException} if the
	 * client did not advertise the mode
	 */
	Mono<AcpSchema.CreateElicitationResponse> createElicitation(AcpSchema.CreateElicitationRequest request);

	/**
	 * Tells the client that the outside interaction of a URL-mode elicitation has finished
	 * ({@code elicitation/complete}).
	 * @param notification the ID of the elicitation that finished
	 * @return a {@code Mono} that completes when the notification has been handed to the transport
	 */
	Mono<Void> completeElicitation(AcpSchema.CompleteElicitationNotification notification);

	/**
	 * Sends a custom extension request to the client and returns its result as the raw JSON value:
	 * a {@code Map}, {@code List}, {@code String}, {@code Number} or {@code Boolean}.
	 * @param method the method name, which must start with {@code _}
	 * @param params the params, any value the JSON mapper can write
	 * @return a {@code Mono} emitting the result, or completing empty when the client answers
	 * {@code "result": null}
	 * @throws IllegalArgumentException if the method name does not start with {@code _}
	 * @see #sendExtRequest(String, Object, TypeRef)
	 */
	Mono<Object> sendExtRequest(String method, Object params);

	/**
	 * Sends a custom extension request ({@code _}-prefixed method name, ACP v1 Extensibility) to
	 * the client and reads its result as the given type, as
	 * {@link AcpAsyncAgent#sendExtRequest(String, Object, TypeRef)} does. A client that does not
	 * handle the method answers "Method not found" ({@code -32601}), which fails the {@code Mono}
	 * with {@link com.agentclientprotocol.sdk.spec.AcpError}. The SDK checks no capability for
	 * extension methods: advertise and check them in the {@code _meta} of the capability objects.
	 * @param <T> the result type
	 * @param method the method name, which must start with {@code _}
	 * @param params the params, any value the JSON mapper can write
	 * @param resultType the type the result is read as
	 * @return a {@code Mono} emitting the result, or completing empty when the client answers
	 * {@code "result": null}
	 * @throws IllegalArgumentException if the method name does not start with {@code _}
	 */
	<T> Mono<T> sendExtRequest(String method, Object params, TypeRef<T> resultType);

	/**
	 * Sends a custom extension notification ({@code _}-prefixed method name) to the client, as
	 * {@link AcpAsyncAgent#sendExtNotification(String, Object)} does. A client without a handler
	 * for it ignores it.
	 * @param method the method name, which must start with {@code _}
	 * @param params the params, any value the JSON mapper can write
	 * @return a {@code Mono} that completes when the notification has been handed to the transport
	 * @throws IllegalArgumentException if the method name does not start with {@code _}
	 */
	Mono<Void> sendExtNotification(String method, Object params);

}
