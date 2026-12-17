package com.enterprise.portal.aop;

import java.time.Duration;

/**
 * Abstraction for fixed-window rate-limit counters (backed by in-memory store or Redis).
 */
public interface RateLimitStore {

    /**
     * Attempts to consume one request slot for {@code rateLimitKey} within the given window.
     *
     * @return {@code true} if the request is allowed, {@code false} when the limit is exceeded
     */
    boolean tryAcquire(String rateLimitKey, int maxRequests, Duration window);
}
