package com.enterprise.portal.aop;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Thread-safe in-memory fixed-window {@link RateLimitStore} using monotonic nanosecond timestamps.
 */
@Component
public class InMemoryRateLimitStore implements RateLimitStore {

    private static final int AUTO_EVICT_THRESHOLD = 10_000;
    private static final long AUTO_EVICT_COOLDOWN_NANOS = Duration.ofSeconds(5).toNanos();

    private final ConcurrentHashMap<String, WindowCounter> store = new ConcurrentHashMap<>();
    private final LongSupplier nanoTimeSource;
    private final AtomicBoolean evicting = new AtomicBoolean(false);
    private volatile long lastAutoEvictNanos;

    // chỉ định constructor mặc định cho Spring vì class có thêm constructor nhận fake clock cho test
    @Autowired
    public InMemoryRateLimitStore() {
        this(System::nanoTime);
    }

    InMemoryRateLimitStore(LongSupplier nanoTimeSource) {
        if (nanoTimeSource == null) {
            throw new IllegalArgumentException("nanoTimeSource must not be null");
        }
        this.nanoTimeSource = nanoTimeSource;
        this.lastAutoEvictNanos = nanoTimeSource.getAsLong() - AUTO_EVICT_COOLDOWN_NANOS;
    }

    @Override
    public boolean tryAcquire(String rateLimitKey, int maxRequests, Duration window) {
        if (rateLimitKey == null || rateLimitKey.isBlank()) {
            throw new IllegalArgumentException("rateLimitKey must not be null or blank");
        }
        if (maxRequests <= 0) {
            throw new IllegalArgumentException("maxRequests must be positive");
        }
        if (window == null || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("window must be positive");
        }

        long nowNanos = this.nanoTimeSource.getAsLong();
        long windowNanos = window.toNanos();
        AtomicBoolean allowed = new AtomicBoolean(false);

        // kiểm tra hết hạn và tăng bộ đếm atomic trong compute() để chặn TOCTOU race condition
        this.store.compute(rateLimitKey, (key, existing) -> {
            if (existing == null || isExpired(nowNanos, existing.expiresAtNanos())) {
                allowed.set(true);
                return new WindowCounter(1, nowNanos + windowNanos);
            }
            if (existing.count() < maxRequests) {
                allowed.set(true);
                return new WindowCounter(existing.count() + 1, existing.expiresAtNanos());
            }
            allowed.set(false);
            return existing;
        });

        // Dọn bucket hết hạn bên ngoài compute() nếu map phình lớn để tránh giữ rác lâu dài trên Heap
        if (this.store.size() > AUTO_EVICT_THRESHOLD) {
            tryAutoEvict(nowNanos);
        }
        return allowed.get();
    }

    /**
     * Removes expired window buckets from memory.
     */
    public int evictExpired() {
        long nowNanos = this.nanoTimeSource.getAsLong();
        int removed = 0;
        for (Map.Entry<String, WindowCounter> entry : this.store.entrySet()) {
            WindowCounter counter = entry.getValue();
            if (isExpired(nowNanos, counter.expiresAtNanos())
                    && this.store.remove(entry.getKey(), counter)) {
                removed++;
            }
        }
        return removed;
    }

    /**
     * Clears all stored counters.
     */
    public void clear() {
        this.store.clear();
    }

    private static boolean isExpired(long nowNanos, long expiresAtNanos) {
        // So sánh bằng phép trừ có dấu để an toàn wrap-around 64-bit của System.nanoTime()
        return nowNanos - expiresAtNanos >= 0L;
    }

    private void tryAutoEvict(long nowNanos) {
        // Khóa single-flight + cooldown 5s để tránh hàng trăm luồng Tomcat cùng quét O(n) đốt 100% CPU khi bị DDoS IP
        if (nowNanos - this.lastAutoEvictNanos < AUTO_EVICT_COOLDOWN_NANOS) {
            return;
        }
        if (!this.evicting.compareAndSet(false, true)) {
            return;
        }
        try {
            this.lastAutoEvictNanos = nowNanos;
            evictExpired();
        } finally {
            this.evicting.set(false);
        }
    }

    private record WindowCounter(int count, long expiresAtNanos) {
    }
}
