/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.agent.support.resolver;

import com.agentclientprotocol.sdk.agent.support.invocation.AcpInvocationContext;
import com.agentclientprotocol.sdk.agent.support.invocation.AcpMethodParameter;
import com.agentclientprotocol.sdk.spec.AcpCaller;
import org.jspecify.annotations.Nullable;

/**
 * Supplies an {@link AcpCaller} parameter: who sent the request or notification being handled, as
 * the client declared it in the message's {@code _meta} ({@link AcpInvocationContext#getCaller()}).
 * Use it when several people share one connection or session, as an application that serves its
 * agent in process to many users does, and a handler method needs to know whose prompt or new
 * session it is handling. It is one of the built-in {@link ArgumentResolver}s that
 * {@link com.agentclientprotocol.sdk.agent.support.AcpAgentSupport AcpAgentSupport} registers by
 * default, so an application never creates or registers it: it declares the parameter.
 *
 * <p>Any handler method can take one, extension methods included (for those, the caller is read
 * from params taken as a {@code Map}). The parameter's type must be exactly {@code AcpCaller}. A
 * request that names no caller, or a malformed one, gives {@code null}, so the method decides what
 * an anonymous request means; {@link #resolveArgument} never throws.
 *
 * <p>The caller is the client's claim, not authentication: take a {@link java.security.Principal}
 * parameter ({@link PrincipalResolver}) for the user the host authenticated. In process, the
 * application is the client and names the caller itself, so the claim is the application's. During
 * a prompt turn, the permission requests the method sends through its prompt context carry this
 * caller on to the client; the person who answered is in the response's own {@code _meta}, read
 * with {@link AcpCaller#fromMeta(java.util.Map) AcpCaller.fromMeta(response.meta())}.
 *
 * @author Mark Pollack
 * @since 0.83.0
 */
public class AcpCallerResolver implements ArgumentResolver {

	@Override
	public boolean supportsParameter(AcpMethodParameter parameter) {
		return parameter.getParameterType() == AcpCaller.class;
	}

	@Override
	public @Nullable Object resolveArgument(AcpMethodParameter parameter, AcpInvocationContext context) {
		return context.getCaller().orElse(null);
	}

}
