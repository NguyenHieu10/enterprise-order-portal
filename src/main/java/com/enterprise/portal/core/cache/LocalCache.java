package com.enterprise.portal.core.cache;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Function;

/**
 * Thread-safe in-memory key-value cache with per-entry time-to-live (TTL) expiration.
 *
 * @param <K> non-null key type with proper {@code equals}/{@code hashCode}
 * @param <V> non-null value type
 */
public interface LocalCache<K, V> extends AutoCloseable {

    void put(K key, V value, Duration ttl);

    Optional<V> get(K key);

    /**
     * Returns the cached value if present and unexpired; otherwise invokes {@code loader}
     * atomically per key and caches non-null results with the given TTL.
     */
    V getOrCompute(K key, Duration ttl, Function<? super K, ? extends V> loader);

    void evict(K key);

    void clear();

    int size();

    @Override
    void close();
}
