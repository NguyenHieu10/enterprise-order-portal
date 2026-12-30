package com.enterprise.portal.service;

import java.time.Duration;
import java.util.Optional;

/**
 * Atomic store backing HTTP {@code Idempotency-Key} deduplication for order placement.
 */
public interface OrderIdempotencyStore {

    /**
     * Atomically acquires an idempotency slot using {@code SET NX EX} semantics.
     *
     * @return {@code true} only if the key did not exist and was acquired by this caller
     */
    boolean tryAcquire(String scopedKey, IdempotencyRecord inProgressRecord, Duration lockTtl);

    /**
     * Loads the current idempotency record for an already-acquired key, if still present.
     */
    Optional<IdempotencyRecord> find(String scopedKey);

    /**
     * Persists the final completed response with the full idempotency retention TTL.
     */
    void saveCompleted(String scopedKey, IdempotencyRecord completedRecord, Duration retentionTtl);

    /**
     * Atomically releases an in-progress slot only if it is still owned by {@code expectedOwnerToken},
     * preventing a slow caller from deleting another request's lock or completed response.
     *
     * @return {@code true} if the matching in-progress lock was deleted
     */
    boolean releaseIfOwner(String scopedKey, String expectedOwnerToken);

    /**
     * Unconditionally releases an idempotency key (prefer {@link #releaseIfOwner(String, String)} in production paths).
     */
    void release(String scopedKey);
}
