/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.identity;

import java.security.Principal;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import com.agentclientprotocol.sdk.util.Assert;
import com.agentclientprotocol.sdk.util.Strings;
import org.jspecify.annotations.Nullable;

/**
 * The user a message is for, as the application's security framework authenticated them: a
 * subject, the issuer that vouches for it, the user's authorities, and the framework's own object
 * for the user (Spring Security's {@code Authentication}, Quarkus's {@code SecurityIdentity},
 * Micronaut's {@code Authentication}, or a plain {@link Principal}). Use it in an agent to know whose
 * request a handler serves, and in a framework adapter to move the user between the framework's
 * security context and the SDK.
 *
 * <p><b>Where it comes from.</b> The SDK carries an identity beside each message inside the JVM; it
 * is never written to the wire. In process, the client takes it from the sending thread's security
 * context when the application sends ({@link AcpIdentityCapture}); over HTTP, the endpoint takes it
 * from each request the host's security authenticated. Over stdio there is none. On the agent side a
 * handler receives it as a parameter, from {@code PromptContext.getIdentity()}, or, with a
 * framework adapter, in the framework's own security context for the duration of the handler
 * ({@link AcpIdentityScope}).
 *
 * <p><b>Equality.</b> Two identities are equal when their issuers and subjects are: the user, not
 * the moment. Authorities and the native object do not take part, so the identity of a later
 * request with refreshed authorities still equals the one that opened a connection or created a
 * session. The SDK compares identities this way to bind an HTTP connection to its user and to
 * check who may act on a session.
 *
 * <p>It is not the {@link com.agentclientprotocol.sdk.spec.AcpCaller} a client declares in
 * {@code _meta}: that is a claim the peer sends, this is what the host's security established. A
 * client derives a caller from its identity ({@code AcpCaller.of(identity)}), never the reverse.
 *
 * @author Mark Pollack
 * @since 0.83.0
 */
public final class AcpIdentity {

	private final String subject;

	private final @Nullable String issuer;

	private final Set<String> authorities;

	private final @Nullable Object nativeIdentity;

	/**
	 * Creates an identity; {@code authorities} is copied.
	 * @param subject who the user is to the issuer, such as a user name or a token's {@code sub}
	 * claim; not blank
	 * @param issuer who vouches for the subject, such as a token issuer or a realm; null when the
	 * application has one source of users
	 * @param authorities the user's authorities or roles, in the framework's own spelling; never
	 * null
	 * @param nativeIdentity the framework's object for the user, which framework adapters restore
	 * and inject; null for none
	 * @throws IllegalArgumentException if {@code subject} is blank, or {@code authorities} is null or
	 * holds a null
	 */
	public AcpIdentity(String subject, @Nullable String issuer, Collection<String> authorities,
			@Nullable Object nativeIdentity) {
		Assert.hasText(subject, "The subject must not be blank");
		Assert.notNull(authorities, "The authorities must not be null");
		Set<String> copy = new LinkedHashSet<>();
		for (String authority : authorities) {
			Assert.notNull(authority, "An authority must not be null");
			copy.add(authority);
		}
		this.subject = subject;
		this.issuer = issuer;
		this.authorities = Collections.unmodifiableSet(copy);
		this.nativeIdentity = nativeIdentity;
	}

	/**
	 * Creates an identity with only a subject: no issuer, no authorities, no native object.
	 * @param subject the subject; not blank
	 * @return the identity
	 */
	public static AcpIdentity of(String subject) {
		return new AcpIdentity(subject, null, Collections.<String>emptySet(), null);
	}

	/**
	 * Creates the identity of an authenticated {@link Principal}, as a host without a framework
	 * adapter reports it: its name is the subject, and the principal itself the native object.
	 * @param principal the principal
	 * @return the identity, or null when {@code principal} is null or its name is blank
	 */
	public static @Nullable AcpIdentity of(@Nullable Principal principal) {
		if (principal == null) {
			return null;
		}
		String name = principal.getName();
		return Strings.isBlank(name) ? null : new AcpIdentity(name, null, Collections.<String>emptySet(), principal);
	}

	/**
	 * Returns the subject: who the user is to the issuer.
	 * @return the subject, never blank
	 */
	public String subject() {
		return this.subject;
	}

	/**
	 * Returns the issuer that vouches for the subject.
	 * @return the issuer, or null when there is none
	 */
	public @Nullable String issuer() {
		return this.issuer;
	}

	/**
	 * Returns the user's authorities, as the framework spells them (for Spring Security,
	 * {@code ROLE_SUPERVISOR} or {@code SCOPE_claims.read}).
	 * @return the authorities, unmodifiable, in the order given; empty when there are none
	 */
	public Set<String> authorities() {
		return this.authorities;
	}

	/**
	 * Returns whether the user has an authority.
	 * @param authority the authority, spelled as the framework spells it
	 * @return true if {@link #authorities()} contains it
	 */
	public boolean hasAuthority(String authority) {
		return this.authorities.contains(authority);
	}

	/**
	 * Returns the framework's object for the user.
	 * @return the native object, or null when the identity has none
	 */
	public @Nullable Object nativeIdentity() {
		return this.nativeIdentity;
	}

	/**
	 * Returns the framework's object for the user when it is of the given type, as a framework
	 * adapter reads back the object it captured.
	 * @param <T> the type
	 * @param type the type, such as Spring Security's {@code Authentication}
	 * @return the native object, or empty when there is none or it is of another type
	 */
	public <T> Optional<T> nativeIdentity(Class<T> type) {
		return type.isInstance(this.nativeIdentity) ? Optional.of(type.cast(this.nativeIdentity)) : Optional.empty();
	}

	/**
	 * Returns the user as a {@link Principal}: the native object when it is one (Spring Security's
	 * {@code Authentication} is), otherwise a principal whose name is the subject.
	 * @return the principal, never null
	 */
	public Principal principal() {
		if (this.nativeIdentity instanceof Principal) {
			Principal principal = (Principal) this.nativeIdentity;
			return principal;
		}
		String name = this.subject;
		return () -> name;
	}

	/**
	 * Returns whether {@code other} is the same user: the same issuer and subject.
	 * @param other the object to compare with
	 * @return true for an identity with equal issuer and subject
	 */
	@Override
	public boolean equals(@Nullable Object other) {
		if (this == other) {
			return true;
		}
		if (!(other instanceof AcpIdentity)) {
			return false;
		}
		AcpIdentity that = (AcpIdentity) other;
		return this.subject.equals(that.subject) && Objects.equals(this.issuer, that.issuer);
	}

	@Override
	public int hashCode() {
		return Objects.hash(this.subject, this.issuer);
	}

	/**
	 * Names the user without the native object, whose own {@code toString()} may print
	 * credentials.
	 * @return the subject, issuer and authorities
	 */
	@Override
	public String toString() {
		return "AcpIdentity[subject=" + this.subject + ((this.issuer != null) ? ", issuer=" + this.issuer : "")
				+ ", authorities=" + this.authorities + "]";
	}

}
