package com.enterprise.portal.service;

/**
 * Concurrency control strategies for deducting inventory stock during high-concurrency order placement.
 */
public enum StockDeductionStrategy {
    /**
     * Single atomic conditional SQL {@code UPDATE ... WHERE id = ? AND status = 'ACTIVE' AND stock >= ?}.
     */
    ATOMIC_CONDITIONAL_UPDATE,

    /**
     * Pessimistic row-level exclusive lock ({@code SELECT ... FOR UPDATE ORDER BY id ASC}) preventing deadlocks.
     */
    PESSIMISTIC_LOCK,

    /**
     * JPA {@code @Version} optimistic concurrency control with bounded independent-transaction retries.
     */
    OPTIMISTIC_LOCK
}
