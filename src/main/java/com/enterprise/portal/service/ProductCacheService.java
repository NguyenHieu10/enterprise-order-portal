package com.enterprise.portal.service;

import com.enterprise.portal.dto.response.ProductResponse;
import java.util.Collection;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Cache-Aside contract for product details with penetration, avalanche, and stampede protection.
 */
public interface ProductCacheService {

    /**
     * Loads a product from Redis if cached (or returns empty immediately if a null-marker is cached),
     * falling back to {@code dbLoader} under single-flight coordination on cache miss.
     */
    Optional<ProductResponse> getOrLoad(Long productId, Supplier<Optional<ProductResponse>> dbLoader);

    /**
     * Evicts both positive and null-marker cache entries for a single product ID.
     */
    void evict(Long productId);

    /**
     * Evicts both positive and null-marker cache entries for all given product IDs in a single batch call.
     */
    void evictAll(Collection<Long> productIds);
}
