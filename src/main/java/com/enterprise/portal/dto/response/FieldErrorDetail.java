package com.enterprise.portal.dto.response;

/**
 * Immutable detail describing a single field or cross-field validation violation.
 */
public record FieldErrorDetail(String field, String message) {
}
