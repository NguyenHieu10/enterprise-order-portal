package com.enterprise.portal.core.cache;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bounded, thread-safe in-memory cache backed by {@link ConcurrentHashMap}
 * combining lazy eviction on read with periodic daemon cleanup.
 */
public class InMemoryTtlCache<K, V> implements LocalCache<K, V> {

    private static final Logger log = LoggerFactory.getLogger(InMemoryTtlCache.class);

    private final ConcurrentHashMap<K, CacheEntry<V>> store = new ConcurrentHashMap<>();
    private final int maxSize;
    private final LongSupplier nanoClock;
    private final ScheduledExecutorService cleaner;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public InMemoryTtlCache(int maxSize, Duration cleanupInterval) {
        this(maxSize, cleanupInterval, System::nanoTime);
    }

    InMemoryTtlCache(int maxSize, Duration cleanupInterval, LongSupplier nanoClock) {
        if (maxSize <= 0) {
            throw new IllegalArgumentException("maxSize must be positive");
        }
        requirePositiveDuration(cleanupInterval, "cleanupInterval");
        requireNotNull(nanoClock, "nanoClock");

        this.maxSize = maxSize;
        this.nanoClock = nanoClock;
        this.cleaner = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "local-cache-cleaner");
            // daemon thread để cache chưa đóng không chặn quá trình JVM shutdown
            thread.setDaemon(true);
            return thread;
        });
        long intervalNanos = cleanupInterval.toNanos();
        this.cleaner.scheduleWithFixedDelay(this::runCleanupSafely, intervalNanos, intervalNanos, TimeUnit.NANOSECONDS);
    }

    @Override
    public void put(K key, V value, Duration ttl) {
        ensureOpen();
        requireNotNull(key, "key");
        requireNotNull(value, "value");
        requirePositiveDuration(ttl, "ttl");

        if (!store.containsKey(key) && store.size() >= maxSize) {
            evictOverflow(maxSize - 1, key);
        }
        long expiresAtNanos = nanoClock.getAsLong() + ttl.toNanos();
        CacheEntry<V> newEntry = new CacheEntry<>(value, expiresAtNanos);
        store.put(key, newEntry);
        if (closed.get()) {
            store.remove(key, newEntry);
            throw new IllegalStateException("Cache has been closed");
        }
        if (store.size() > maxSize) {
            evictOverflow(maxSize, key);
        }
    }

    @Override
    public Optional<V> get(K key) {
        requireNotNull(key, "key");
        CacheEntry<V> entry = store.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        if (entry.isExpired(nanoClock.getAsLong())) {
            // xóa có điều kiện để tránh xóa nhầm entry mới hơn vừa được luồng khác ghi vào
            store.remove(key, entry);
            return Optional.empty();
        }
        return Optional.of(entry.value());
    }

    @Override
    public V getOrCompute(K key, Duration ttl, Function<? super K, ? extends V> loader) {
        ensureOpen();
        requireNotNull(key, "key");
        requirePositiveDuration(ttl, "ttl");
        requireNotNull(loader, "loader");

        long now = nanoClock.getAsLong();
        CacheEntry<V> existing = store.get(key);
        if (existing != null && !existing.isExpired(now)) {
            return existing.value();
        }

        CacheEntry<V> computed = store.compute(key, (k, current) -> {
            long computeNow = nanoClock.getAsLong();
            if (current != null && !current.isExpired(computeNow)) {
                return current;
            }
            V loaded = loader.apply(k);
            if (loaded == null) {
                return null;
            }
            return new CacheEntry<>(loaded, computeNow + ttl.toNanos());
        });
        if (closed.get()) {
            if (computed != null) {
                store.remove(key, computed);
            }
            throw new IllegalStateException("Cache has been closed");
        }
        // giới hạn dung lượng bên ngoài compute() để tránh cập nhật đệ quy và bucket deadlock
        if (computed != null && store.size() > maxSize) {
            evictOverflow(maxSize, key);
        }
        return computed != null ? computed.value() : null;
    }

    @Override
    public void evict(K key) {
        requireNotNull(key, "key");
        store.remove(key);
    }

    @Override
    public void clear() {
        store.clear();
    }

    @Override
    public int size() {
        evictExpired();
        return store.size();
    }

    /**
     * Removes all expired entries currently present in the cache.
     *
     * @return number of expired entries removed
     */
    public int evictExpired() {
        long now = nanoClock.getAsLong();
        int removed = 0;
        for (Map.Entry<K, CacheEntry<V>> entry : store.entrySet()) {
            if (entry.getValue().isExpired(now) && store.remove(entry.getKey(), entry.getValue())) {
                removed++;
            }
        }
        return removed;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            cleaner.shutdownNow();
            store.clear();
        }
    }

    private void runCleanupSafely() {
        try {
            evictExpired();
        } catch (RuntimeException e) {
            // bắt RuntimeException để ScheduledExecutorService không tự hủy các lượt dọn tiếp theo
            log.warn("Scheduled cache cleanup failed", e);
        }
    }

    private void evictOverflow(int targetMaxSize, K protectedKey) {
        if (store.size() <= targetMaxSize) {
            return;
        }
        evictExpired();
        while (store.size() > targetMaxSize) {
            K victimKey = null;
            CacheEntry<V> victimEntry = null;
            for (Map.Entry<K, CacheEntry<V>> entry : store.entrySet()) {
                if (entry.getKey().equals(protectedKey)) {
                    continue;
                }
                if (victimEntry == null || entry.getValue().expiresAtNanos() - victimEntry.expiresAtNanos() < 0L) {
                    victimKey = entry.getKey();
                    victimEntry = entry.getValue();
                }
            }
            if (victimEntry == null) {
                break;
            }
            store.remove(victimKey, victimEntry);
        }
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("Cache has been closed");
        }
    }

    private static void requireNotNull(Object value, String fieldName) {
        if (value == null) {
            throw new IllegalArgumentException(fieldName + " must not be null");
        }
    }

    private static void requirePositiveDuration(Duration duration, String fieldName) {
        if (duration == null || duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException(fieldName + " must be positive");
        }
    }

    int rawSize() {
        return store.size();
    }

    private record CacheEntry<V>(V value, long expiresAtNanos) {

        boolean isExpired(long nowNanos) {
            // dùng phép trừ có dấu để an toàn khi System.nanoTime() wrap-around 64-bit
            return nowNanos - expiresAtNanos >= 0L;
        }
    }
}
