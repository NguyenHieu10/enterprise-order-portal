package com.enterprise.portal.event;

/**
 * Port for persisting audit records produced by order lifecycle events.
 */
@FunctionalInterface
public interface OrderAuditWriter {

    void writeAudit(OrderCreatedEvent event);

    // giữ default method để tương thích ngược với @FunctionalInterface và các implementation chỉ xử lý sự kiện tạo đơn
    default void writeStatusChangeAudit(OrderStatusChangedEvent event) {
    }
}
