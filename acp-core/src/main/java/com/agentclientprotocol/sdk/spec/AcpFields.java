/*
 * Copyright 2026-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.spec;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The schema type's fields in declaration order, read once per type. A record's components came
 * in that order from {@code getRecordComponents()}; a class's fields come in the same order from
 * {@code getDeclaredFields()}, and the synthetic ones ({@code this$0}, jacoco's) are skipped.
 */
final class AcpFields {

	private static final ClassValue<List<Field>> FIELDS = new ClassValue<List<Field>>() {
		@Override
		protected List<Field> computeValue(Class<?> type) {
			List<Field> declared = new ArrayList<>();
			for (Field field : type.getDeclaredFields()) {
				if (!field.isSynthetic() && !Modifier.isStatic(field.getModifiers())) {
					declared.add(field);
				}
			}
			return Collections.unmodifiableList(declared);
		}
	};

	private AcpFields() {
	}

	static List<Field> of(Class<?> type) {
		return FIELDS.get(type);
	}

}
