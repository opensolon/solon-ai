/*
 * Copyright 2026-2026 the original author or authors.
 */

/**
 * Forwarding between two ACP connections: an agent that is itself the client of another agent
 * passes that agent's turn up to its own client through the current prompt turn
 * ({@link com.agentclientprotocol.sdk.forward.AcpForwarder}). It is the one package that uses both
 * the client and the agent runtime.
 *
 * <p>
 * The package is null-marked: every type is non-null unless annotated
 * {@link org.jspecify.annotations.Nullable @Nullable}.
 * </p>
 */
@NullMarked
package com.agentclientprotocol.sdk.forward;

import org.jspecify.annotations.NullMarked;
