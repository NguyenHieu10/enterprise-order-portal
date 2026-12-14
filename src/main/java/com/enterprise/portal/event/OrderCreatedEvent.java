package com.enterprise.portal.event;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Domain event emitted after an order has been persisted and committed.
 */
public record OrderCreatedEvent(
        Long orderId,
        String orderCode,
        Long customerId,
        String customerName,
        BigDecimal totalAmount,
        String actorUsername,
        String actorRole,
        String clientIp,
        String traceId,
        Instant occurredAt) {
}
