/*
 * Copyright 2026-2026 the original author or authors.
 */

/**
 * Who a message is for, as the application's security framework authenticated them: the
 * {@link com.agentclientprotocol.sdk.identity.AcpIdentity} the SDK carries beside each message
 * inside the JVM and never puts on the wire, the two SPIs a framework adapter implements to
 * connect its security context to it ({@link com.agentclientprotocol.sdk.identity.AcpIdentityCapture}
 * on the client side, {@link com.agentclientprotocol.sdk.identity.AcpIdentityScope} on the agent
 * side), and the check of who may act on a session
 * ({@link com.agentclientprotocol.sdk.identity.AcpSessionAccess}).
 *
 * <p>
 * The package is null-marked: every type is non-null unless annotated
 * {@link org.jspecify.annotations.Nullable @Nullable}.
 * </p>
 */
@NullMarked
package com.agentclientprotocol.sdk.identity;

import org.jspecify.annotations.NullMarked;
