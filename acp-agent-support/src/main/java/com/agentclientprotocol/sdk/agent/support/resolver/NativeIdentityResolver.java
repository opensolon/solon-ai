/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.agent.support.resolver;

import com.agentclientprotocol.sdk.agent.support.invocation.AcpInvocationContext;
import com.agentclientprotocol.sdk.agent.support.invocation.AcpMethodParameter;
import com.agentclientprotocol.sdk.identity.AcpIdentity;
import com.agentclientprotocol.sdk.util.Assert;
import org.jspecify.annotations.Nullable;

/**
 * Supplies a parameter of a security framework's own type for the signed-in user, such as Spring
 * Security's {@code Authentication}, Quarkus's {@code SecurityIdentity} or Micronaut's
 * {@code Authentication}: the object a framework adapter captured into the message's
 * {@link AcpIdentity} ({@link AcpIdentity#nativeIdentity(Class)}). A framework integration
 * registers one for its type, as a custom resolver
 * ({@code AcpAgentSupport.Builder.argumentResolver}), so a handler method takes what the framework
 * always injects:
 *
 * <pre>{@code
 * AcpAgentSupport.create(agent).argumentResolver(new NativeIdentityResolver(Authentication.class));
 *
 * @Prompt
 * String prompt(PromptRequest request, Authentication user) { ... }
 * }</pre>
 *
 * <p>It supports parameters declared as {@code type} or a subtype of it (such as a
 * {@code JwtAuthenticationToken} parameter for {@code Authentication}). The value is {@code null} when the
 * message has no identity, or its native object is not of the parameter's type (an identity a
 * host without the framework's adapter created); {@link #resolveArgument} never throws. Being a
 * custom resolver it is asked before the built-in ones, extension methods included, so a
 * parameter of its type is never taken for an extension method's params.
 *
 * @author Mark Pollack
 * @since 0.83.0
 */
public class NativeIdentityResolver implements ArgumentResolver {

	private final Class<?> type;

	/**
	 * Creates a resolver for the framework's type.
	 * @param type the type of the framework's object for the user, such as Spring Security's
	 * {@code Authentication}
	 * @throws IllegalArgumentException if {@code type} is null, {@code Object} or
	 * {@code java.security.Principal}
	 */
	public NativeIdentityResolver(Class<?> type) {
		Assert.notNull(type, "The type must not be null");
		Assert.isTrue(type != Object.class && type != java.security.Principal.class,
				"The type must be a framework's own type, not Object or Principal");
		this.type = type;
	}

	@Override
	public boolean supportsParameter(AcpMethodParameter parameter) {
		return this.type.isAssignableFrom(parameter.getParameterType());
	}

	@Override
	public @Nullable Object resolveArgument(AcpMethodParameter parameter, AcpInvocationContext context) {
		return context.getIdentity()
			.flatMap(identity -> identity.nativeIdentity(parameter.getParameterType()))
			.orElse(null);
	}

}
