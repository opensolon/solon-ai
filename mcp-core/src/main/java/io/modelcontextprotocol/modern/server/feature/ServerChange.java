/*
 * Copyright 2026-2026 the original author or authors.
 */

package io.modelcontextprotocol.modern.server.feature;

import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.SubscriptionFilter;
import io.modelcontextprotocol.util.Assert;

import java.util.Collections;
import java.util.Objects;

/**
 * A change a {@link McpChangePublisher} emits for {@code subscriptions/listen} to forward
 * as a notification, to the streams whose honoured filter covers it. The core changes are
 * the nested classes; an extension defines its own, for the filter fields it honours.
 *
 * @author Dariusz Jędrzejczyk
 */
public interface ServerChange {

	/**
	 * The method of the notification the change is sent as.
	 */
	String method();

	/**
	 * The params of the notification, without {@code _meta}, which the stream adds; a
	 * value the server's JSON mapper turns into an object.
	 */
	default Object params() {
		return Collections.emptyMap();
	}

	/**
	 * Whether a stream that agreed to {@code honoured} receives this change.
	 */
	boolean isHonouredBy(SubscriptionFilter honoured);

	final class ToolsListChanged implements ServerChange {

		@Override
		public String method() {
			return McpSchema.METHOD_NOTIFICATION_TOOLS_LIST_CHANGED;
		}

		@Override
		public boolean isHonouredBy(SubscriptionFilter honoured) {
			return honoured.wantsToolsListChanged();
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			return o instanceof ToolsListChanged;
		}

		@Override
		public int hashCode() {
			return 0;
		}

		@Override
		public String toString() {
			return "ToolsListChanged[]";
		}

	}

	final class PromptsListChanged implements ServerChange {

		@Override
		public String method() {
			return McpSchema.METHOD_NOTIFICATION_PROMPTS_LIST_CHANGED;
		}

		@Override
		public boolean isHonouredBy(SubscriptionFilter honoured) {
			return honoured.wantsPromptsListChanged();
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			return o instanceof PromptsListChanged;
		}

		@Override
		public int hashCode() {
			return 0;
		}

		@Override
		public String toString() {
			return "PromptsListChanged[]";
		}

	}

	final class ResourcesListChanged implements ServerChange {

		@Override
		public String method() {
			return McpSchema.METHOD_NOTIFICATION_RESOURCES_LIST_CHANGED;
		}

		@Override
		public boolean isHonouredBy(SubscriptionFilter honoured) {
			return honoured.wantsResourcesListChanged();
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			return o instanceof ResourcesListChanged;
		}

		@Override
		public int hashCode() {
			return 0;
		}

		@Override
		public String toString() {
			return "ResourcesListChanged[]";
		}

	}

	final class ResourceUpdated implements ServerChange {

		private final String uri;

		public ResourceUpdated(String uri) {
			Assert.hasText(uri, "uri must not be empty");
			this.uri = uri;
		}

		public String uri() {
			return this.uri;
		}

		@Override
		public String method() {
			return McpSchema.METHOD_NOTIFICATION_RESOURCES_UPDATED;
		}

		@Override
		public Object params() {
			return Collections.singletonMap("uri", this.uri);
		}

		@Override
		public boolean isHonouredBy(SubscriptionFilter honoured) {
			return honoured.resourceSubscriptionsOrEmpty().contains(this.uri);
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (!(o instanceof ResourceUpdated)) {
				return false;
			}
			ResourceUpdated that = (ResourceUpdated) o;
			return Objects.equals(this.uri, that.uri);
		}

		@Override
		public int hashCode() {
			return Objects.hashCode(this.uri);
		}

		@Override
		public String toString() {
			return "ResourceUpdated[uri=" + this.uri + "]";
		}

	}

}
