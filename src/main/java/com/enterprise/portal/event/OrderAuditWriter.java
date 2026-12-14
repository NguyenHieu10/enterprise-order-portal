package com.enterprise.portal.event;

/**
 * Port for persisting audit records produced by order lifecycle events.
 */
@FunctionalInterface
public interface OrderAuditWriter {

    void writeAudit(OrderCreatedEvent event);
}
