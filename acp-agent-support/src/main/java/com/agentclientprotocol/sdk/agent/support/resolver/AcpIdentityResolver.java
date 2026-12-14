/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.agent.support.resolver;

import com.agentclientprotocol.sdk.agent.support.invocation.AcpInvocationContext;
import com.agentclientprotocol.sdk.agent.support.invocation.AcpMethodParameter;
import com.agentclientprotocol.sdk.identity.AcpIdentity;
import org.jspecify.annotations.Nullable;

/**
 * Supplies an {@link AcpIdentity} parameter: the signed-in user the request or notification is for
 * ({@link AcpInvocationContext#getIdentity()}), with its subject, issuer, authorities and the
 * framework's own object for the user. Use it in an agent that runs in more than one framework, or
 * none; in a single framework, the framework's own type reads more naturally
 * ({@link NativeIdentityResolver}). It is one of the built-in {@link ArgumentResolver}s that
 * {@link com.agentclientprotocol.sdk.agent.support.AcpAgentSupport AcpAgentSupport} registers by
 * default, so an application never creates or registers it: it declares the parameter.
 *
 * <p>Any handler method can take one, extension methods included. The parameter's type must be
 * exactly {@code AcpIdentity}. It is {@code null} over stdio and for an unauthenticated message;
 * {@link #resolveArgument} never throws.
 *
 * @author Mark Pollack
 * @since 0.83.0
 */
public class AcpIdentityResolver implements ArgumentResolver {

	@Override
	public boolean supportsParameter(AcpMethodParameter parameter) {
		return parameter.getParameterType() == AcpIdentity.class;
	}

	@Override
	public @Nullable Object resolveArgument(AcpMethodParameter parameter, AcpInvocationContext context) {
		return context.getIdentity().orElse(null);
	}

}
