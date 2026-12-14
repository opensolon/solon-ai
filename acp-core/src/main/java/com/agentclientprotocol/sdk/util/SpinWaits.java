/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.util;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement;
import org.jspecify.annotations.Nullable;

/**
 * {@code Thread.onSpinWait()} where the JDK has it (9 and later), without needing JDK 9 to
 * compile: a spin hint changes no behavior, so a plain return is a correct Java 8 fallback.
 *
 * <p>Internal to the SDK; not part of its API.
 */
final class SpinWaits {

	/** {@code Thread.onSpinWait()}, or null before JDK 9. */
	private static final @Nullable MethodHandle ON_SPIN_WAIT = lookupOnSpinWait();

	private SpinWaits() {
	}

	// See VirtualThreads: invokeExact's descriptor comes from the call site, which no Java 8
	// signature list can describe.
	@IgnoreJRERequirement
	static void onSpinWait() {
		if (ON_SPIN_WAIT != null) {
			try {
				ON_SPIN_WAIT.invokeExact();
			}
			catch (Throwable e) {
				// A hint only: nothing depends on it.
			}
		}
	}

	private static @Nullable MethodHandle lookupOnSpinWait() {
		try {
			return MethodHandles.publicLookup()
				.findStatic(Thread.class, "onSpinWait", MethodType.methodType(void.class));
		}
		catch (ReflectiveOperationException e) {
			return null;
		}
	}

}
