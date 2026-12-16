package com.enterprise.portal.dto.response;

import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.util.TraceIdFilter;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.Objects;

import org.slf4j.MDC;

/**
 * Standard response envelope returned by all REST API endpoints.
 */
public record ApiResponse<T>(
        boolean success,
        String code,
        String message,
        @JsonInclude(JsonInclude.Include.NON_NULL) T data,
        String traceId,
        Instant timestamp) {

    public static final String SUCCESS_CODE = "SUCCESS";
    public static final String DEFAULT_SUCCESS_MESSAGE = "Operation completed successfully";

    public static <T> ApiResponse<T> ok(T data) {
        return ok(data, DEFAULT_SUCCESS_MESSAGE);
    }

    public static <T> ApiResponse<T> ok(T data, String message) {
        String resolvedMessage = (message == null || message.isBlank()) ? DEFAULT_SUCCESS_MESSAGE : message.strip();
        return new ApiResponse<>(
                true,
                SUCCESS_CODE,
                resolvedMessage,
                data,
                MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY),
                Instant.now());
    }

    public static ApiResponse<Void> error(ErrorCode errorCode) {
        return error(errorCode, null, null);
    }

    public static ApiResponse<Void> error(ErrorCode errorCode, String message) {
        return error(errorCode, message, null);
    }

    public static <T> ApiResponse<T> error(ErrorCode errorCode, String message, T data) {
        Objects.requireNonNull(errorCode, "errorCode must not be null");
        String resolvedMessage = (message == null || message.isBlank())
                ? errorCode.getDefaultMessage()
                : message.strip();
        return new ApiResponse<>(
                false,
                errorCode.getCode(),
                resolvedMessage,
                data,
                MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY),
                Instant.now());
    }
}
