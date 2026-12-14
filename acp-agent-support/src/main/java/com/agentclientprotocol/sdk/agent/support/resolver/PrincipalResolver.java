/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.agent.support.resolver;

import java.security.Principal;

import com.agentclientprotocol.sdk.agent.support.invocation.AcpInvocationContext;
import com.agentclientprotocol.sdk.agent.support.invocation.AcpMethodParameter;
import org.jspecify.annotations.Nullable;

/**
 * Supplies a {@link Principal} parameter: the signed-in user the request or notification is for
 * ({@link AcpInvocationContext#getPrincipal()}), per message. In process it is the user of the
 * application request that sent the message, over HTTP the user the host's security authenticated
 * for the request that delivered it; when the framework's own object for the user is a
 * {@code Principal} (Spring Security's {@code Authentication} is), the parameter receives that
 * object. It is one of the built-in {@link ArgumentResolver}s that
 * {@link com.agentclientprotocol.sdk.agent.support.AcpAgentSupport AcpAgentSupport} registers by
 * default, so an application never creates or registers it: it declares the parameter.
 *
 * <p>Any handler method can take one, extension methods included. The parameter's type must be
 * exactly {@code java.security.Principal}; for the framework's own type, see
 * {@link NativeIdentityResolver}. It is {@code null} over stdio and for an unauthenticated message;
 * {@link #resolveArgument} never throws.
 *
 * <p>It is a separate value from the per-request {@link com.agentclientprotocol.sdk.spec.AcpCaller}
 * ({@link AcpCallerResolver}), which the client declares; the SDK does not reconcile the two.
 *
 * @author Mark Pollack
 * @since 0.83.0
 */
public class PrincipalResolver implements ArgumentResolver {

	@Override
	public boolean supportsParameter(AcpMethodParameter parameter) {
		return parameter.getParameterType() == Principal.class;
	}

	@Override
	public @Nullable Object resolveArgument(AcpMethodParameter parameter, AcpInvocationContext context) {
		return context.getPrincipal().orElse(null);
	}

}
