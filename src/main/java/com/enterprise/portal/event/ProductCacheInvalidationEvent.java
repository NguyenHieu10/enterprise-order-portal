package com.enterprise.portal.event;

import java.util.Collection;
import java.util.Set;

/**
 * Domain event published inside a MySQL transaction whenever one or more product records change
 * (metadata, price, status, or stock), triggering post-commit Redis cache eviction.
 */
public record ProductCacheInvalidationEvent(Set<Long> productIds) {

    public ProductCacheInvalidationEvent {
        productIds = productIds == null ? Set.of() : Set.copyOf(productIds);
    }

    public static ProductCacheInvalidationEvent of(Long productId) {
        if (productId == null) {
            return new ProductCacheInvalidationEvent(Set.of());
        }
        return new ProductCacheInvalidationEvent(Set.of(productId));
    }

    public static ProductCacheInvalidationEvent of(Collection<Long> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return new ProductCacheInvalidationEvent(Set.of());
        }
        return new ProductCacheInvalidationEvent(Set.copyOf(productIds));
    }
}
