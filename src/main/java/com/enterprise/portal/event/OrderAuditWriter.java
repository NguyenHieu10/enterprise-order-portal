package com.enterprise.portal.event;

/**
 * Port for persisting audit records produced by order lifecycle events.
 */
@FunctionalInterface
public interface OrderAuditWriter {

    void writeAudit(OrderCreatedEvent event);

    // Giữ default method để không phá @FunctionalInterface và các lambda/mock ở bộ test trước
    default void writeStatusChangeAudit(OrderStatusChangedEvent event) {
    }
}
