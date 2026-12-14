/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.agent.support.resolver;

import java.util.List;
import java.util.Arrays;

import com.agentclientprotocol.sdk.agent.support.invocation.AcpInvocationContext;
import com.agentclientprotocol.sdk.agent.support.invocation.AcpMethodParameter;
import com.agentclientprotocol.sdk.annotation.ExtNotification;
import com.agentclientprotocol.sdk.annotation.ExtRequest;
import com.agentclientprotocol.sdk.util.Assert;

/**
 * Supplies the params of an extension method to its handler: the parameter of an
 * {@link ExtRequest @ExtRequest} or {@link ExtNotification @ExtNotification} method that no
 * resolver of the call's surroundings supplies receives the request's or notification's params,
 * already read by the JSON mapper as that parameter's declared type, such as a record or a
 * {@code Map<String, Object>}. It is one of the built-in {@link ArgumentResolver}s that
 * {@link com.agentclientprotocol.sdk.agent.support.AcpAgentSupport AcpAgentSupport} registers by
 * default, the first of them to be asked, so an application never creates or registers it: the
 * method declares the parameter.
 *
 * <p>The call's surroundings are the connection and the user: what {@link #surroundings()} supplies
 * ({@code NegotiatedCapabilities}, {@code AcpSyncAgent} and {@code AcpAsyncAgent}, {@code AcpCaller},
 * {@code AcpIdentity} and {@code java.security.Principal}), and what the agent's custom resolvers
 * supply, such as a framework's own type for the signed-in user ({@link NativeIdentityResolver}).
 * The runtime asks that chain rather than a fixed list of types, so a framework integration adds a
 * type by registering its resolver. Every other parameter is the params, whatever its type or
 * annotations, so a parameter declared as a request type such as {@code PromptRequest}, or as a
 * prompt context, is read from the params too. Building the agent rejects an extension method with
 * more than one such parameter, and registering it rejects one with a {@code @SessionId},
 * {@code @ConfigId} or {@code @ConfigValue} parameter. Params that cannot be read as the declared
 * type are answered with invalid params ({@code -32602}) before the method is called.
 *
 * <p>It works as {@link PromptContextResolver} does otherwise, except that {@link #resolveArgument}
 * never throws: it passes the call's request, which for an extension method is its params.
 *
 * @author Mark Pollack
 */
public class ExtensionParamsResolver implements ArgumentResolver {

	/** Supplies the parameters that are not the params. */
	private final ArgumentResolver surroundings;

	/**
	 * Creates a resolver that leaves the parameters {@link #surroundings()} supplies to them.
	 */
	public ExtensionParamsResolver() {
		this(new ArgumentResolverComposite().addResolvers(surroundings()));
	}

	/**
	 * Creates a resolver that leaves the parameters {@code surroundings} supplies to it; the
	 * runtime passes the agent's custom resolvers followed by {@link #surroundings()}.
	 * @param surroundings the resolvers of an extension method's other parameters
	 * @throws IllegalArgumentException if {@code surroundings} is null
	 */
	public ExtensionParamsResolver(ArgumentResolver surroundings) {
		Assert.notNull(surroundings, "The surroundings must not be null");
		this.surroundings = surroundings;
	}

	/**
	 * Returns new instances of the built-in resolvers whose values an extension method can take
	 * besides its params: {@link CapabilitiesResolver}, {@link AgentResolver},
	 * {@link AcpCallerResolver}, {@link AcpIdentityResolver} and {@link PrincipalResolver}.
	 * @return the resolvers, in that order
	 */
	public static List<ArgumentResolver> surroundings() {
		return Arrays.asList(new CapabilitiesResolver(), new AgentResolver(), new AcpCallerResolver(),
				new AcpIdentityResolver(), new PrincipalResolver());
	}

	@Override
	public boolean supportsParameter(AcpMethodParameter parameter) {
		return (parameter.getMethod().isAnnotationPresent(ExtRequest.class)
				|| parameter.getMethod().isAnnotationPresent(ExtNotification.class))
				&& !this.surroundings.supportsParameter(parameter);
	}

	@Override
	public Object resolveArgument(AcpMethodParameter parameter, AcpInvocationContext context) {
		return context.getRequest();
	}

}
