package com.enterprise.portal.entity.mysql;

/**
 * Lifecycle states of an order and allowed state transitions.
 */
public enum OrderStatus {
    PENDING,
    CONFIRMED,
    PAID,
    SHIPPING,
    COMPLETED,
    CANCELLED;

    public boolean canTransitionTo(OrderStatus target) {
        if (target == null) {
            return false;
        }
        return switch (this) {
            case PENDING -> target == CONFIRMED || target == CANCELLED;
            case CONFIRMED -> target == PAID || target == CANCELLED;
            case PAID -> target == SHIPPING || target == CANCELLED;
            case SHIPPING -> target == COMPLETED;
            case COMPLETED, CANCELLED -> false;
        };
    }
}
