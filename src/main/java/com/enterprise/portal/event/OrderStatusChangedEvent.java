package com.enterprise.portal.event;

import com.enterprise.portal.entity.mysql.OrderStatus;
import java.time.Instant;

/**
 * Domain event emitted when an order transitions between lifecycle states (including cancellation).
 */
public record OrderStatusChangedEvent(
        Long orderId,
        String orderCode,
        OrderStatus previousStatus,
        OrderStatus newStatus,
        String reason,
        String actorUsername,
        String actorRole,
        String traceId,
        Instant occurredAt) {
}
