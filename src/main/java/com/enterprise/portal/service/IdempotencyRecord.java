package com.enterprise.portal.service;

import com.enterprise.portal.dto.response.OrderResponse;
import java.time.Instant;

/**
 * State snapshot persisted in Redis under {@code portal:order:idempotency:{customerId}:{key}}.
 */
public record IdempotencyRecord(
        Status status,
        String requestHash,
        OrderResponse response,
        Instant createdAt,
        String ownerToken) {

    public enum Status {
        IN_PROGRESS,
        COMPLETED
    }

    public static IdempotencyRecord inProgress(String requestHash) {
        return inProgress(requestHash, null);
    }

    public static IdempotencyRecord inProgress(String requestHash, String ownerToken) {
        return new IdempotencyRecord(Status.IN_PROGRESS, requestHash, null, Instant.now(), ownerToken);
    }

    public static IdempotencyRecord completed(String requestHash, OrderResponse response) {
        return new IdempotencyRecord(Status.COMPLETED, requestHash, response, Instant.now(), null);
    }
}
