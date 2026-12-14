/*
 * Copyright 2025-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.spec;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;

/**
 * Finds a required field missing from inbound params or from a response's result. A schema
 * type's field without {@code @Nullable} is one the ACP schema lists as {@code required};
 * Jackson reads an absent one as null, which a handler or caller would only find when it fails
 * on it. Only the schema's wire types ({@link AcpSchema}) are checked: an application's own
 * type, such as an extension method's params, has no schema behind it, and its nullness is its
 * own business.
 *
 * <p>It reads the fields, not record components: a schema type is a final class whose
 * components are {@code private final} fields with a public accessor of the same name, which
 * is what a record used to give. The wire format, and so the set of required fields, is
 * unchanged.
 */
final class RequiredFields {

	private RequiredFields() {
	}

	/**
	 * The JSON path of the first required field that is null, looking into nested schema types
	 * and collections of them; null when none is.
	 */
	static @Nullable String firstMissing(@Nullable Object value) {
		return firstMissing(value, "");
	}

	private static @Nullable String firstMissing(@Nullable Object value, String path) {
		if (value instanceof Collection<?>) {
			Collection<?> collection = (Collection<?>) value;
			return firstMissingInElements(collection, path);
		}
		if (value == null || !isSchemaType(value.getClass())) {
			return null;
		}
		for (Field field : AcpFields.of(value.getClass())) {
			String missing = firstMissingInField(field, value, path);
			if (missing != null) {
				return missing;
			}
		}
		return null;
	}

	private static boolean isSchemaType(Class<?> type) {
		return type.getName().startsWith(AcpSchema.class.getName() + "$");
	}

	private static @Nullable String firstMissingInElements(Collection<?> collection, String path) {
		int index = 0;
		for (Object element : collection) {
			String missing = firstMissing(element, path + "[" + index++ + "]");
			if (missing != null) {
				return missing;
			}
		}
		return null;
	}

	private static @Nullable String firstMissingInField(Field field, Object message, String path) {
		String name = path.isEmpty() ? jsonName(field) : path + "." + jsonName(field);
		Object value = read(field, message);
		if (value != null) {
			return firstMissing(value, name);
		}
		boolean optional = field.getAnnotatedType().isAnnotationPresent(Nullable.class)
				|| field.getType().isPrimitive();
		return optional ? null : name;
	}

	private static String jsonName(Field field) {
		JsonProperty property = field.getAnnotation(JsonProperty.class);
		return (property != null && !property.value().isEmpty()) ? property.value() : field.getName();
	}

	private static @Nullable Object read(Field field, Object message) {
		try {
			Method accessor = message.getClass().getMethod(field.getName());
			return accessor.invoke(message);
		}
		catch (ReflectiveOperationException e) {
			// A type nested in a package this one cannot reach: no check rather than a failure.
			return null;
		}
	}

}
