package com.enterprise.portal.core.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Boundary and abnormal PCL unit tests supplementing {@link InMemoryTtlCacheTest}
 * with 64-bit monotonic clock wrap-around, capacity edge cases, and loader fault isolation.
 */
class InMemoryTtlCacheEdgeCaseUnitTest {

    @Test
    @DisplayName("PCL-CAC-01: Handles System.nanoTime() 64-bit wrap-around across Long.MAX_VALUE safely")
    void shouldHandleMonotonicClockWrapAroundAcrossLongMaxValue() {
        // Khởi tạo đồng hồ giả ngay sát Long.MAX_VALUE để expiresAtNanos tràn sang miền số âm 64-bit
        AtomicLong fakeClock = new AtomicLong(Long.MAX_VALUE - Duration.ofMillis(50).toNanos());
        try (InMemoryTtlCache<String, String> cache =
                new InMemoryTtlCache<>(4, Duration.ofMinutes(5), fakeClock::get)) {
            cache.put("wrap-key", "alive", Duration.ofMillis(100));

            // Cộng 60ms: đồng hồ đã vượt qua Long.MAX_VALUE sang số âm nhưng mới trôi 60ms < 100ms
            fakeClock.addAndGet(Duration.ofMillis(60).toNanos());
            assertThat(fakeClock.get()).isNegative();
            assertThat(cache.get("wrap-key")).contains("alive");

            // Cộng thêm 40ms (đủ 100ms): phép trừ có dấu now - expiresAt >= 0L báo hết hạn chuẩn xác
            fakeClock.addAndGet(Duration.ofMillis(40).toNanos());
            assertThat(cache.get("wrap-key")).isEmpty();
        }
    }

    @Test
    @DisplayName("PCL-CAC-02: Overwriting an existing key at full capacity does not evict other live keys")
    void shouldNotEvictOtherKeysWhenUpdatingExistingKeyAtMaxSize() {
        AtomicLong fakeClock = new AtomicLong(1_000_000L);
        try (InMemoryTtlCache<String, String> cache =
                new InMemoryTtlCache<>(2, Duration.ofMinutes(5), fakeClock::get)) {
            cache.put("k1", "v1-old", Duration.ofSeconds(10));
            cache.put("k2", "v2-live", Duration.ofSeconds(20));

            cache.put("k1", "v1-new", Duration.ofSeconds(30));

            assertThat(cache.size()).isEqualTo(2);
            assertThat(cache.get("k1")).contains("v1-new");
            assertThat(cache.get("k2")).contains("v2-live");
        }
    }

    @Test
    @DisplayName("PCL-CAC-03: Propagates loader RuntimeException without storing corrupt entry in cache")
    void shouldPropagateLoaderFailureWithoutPoisoningCache() {
        AtomicLong fakeClock = new AtomicLong(1_000_000L);
        try (InMemoryTtlCache<String, String> cache =
                new InMemoryTtlCache<>(4, Duration.ofMinutes(5), fakeClock::get)) {
            assertThatThrownBy(() -> cache.getOrCompute("k-fail", Duration.ofSeconds(10), k -> {
                throw new IllegalStateException("Downstream loader failure");
            }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Downstream loader failure");

            assertThat(cache.get("k-fail")).isEmpty();
            assertThat(cache.size()).isZero();

            // Lần gọi tiếp theo với loader khỏe phải nạp và lưu bình thường (không bị kẹt trạng thái hỏng)
            String recovered = cache.getOrCompute("k-fail", Duration.ofSeconds(10), k -> "recovered-value");
            assertThat(recovered).isEqualTo("recovered-value");
            assertThat(cache.get("k-fail")).contains("recovered-value");
        }
    }

    @Test
    @DisplayName("PCL-CAC-04: Evicts earliest-expiring victim on getOrCompute overflow while protecting computed key")
    void shouldEvictEarliestExpiringVictimAndProtectComputedKeyOnOverflow() {
        AtomicLong fakeClock = new AtomicLong(1_000_000L);
        try (InMemoryTtlCache<String, String> cache =
                new InMemoryTtlCache<>(2, Duration.ofMinutes(5), fakeClock::get)) {
            cache.put("k1", "v1", Duration.ofSeconds(10));
            cache.put("k2", "v2", Duration.ofSeconds(30));

            // k3 có TTL ngắn nhất (5s) nhưng là protectedKey vừa tính -> nạn nhân bị đuổi phải là k1
            String computed = cache.getOrCompute("k3", Duration.ofSeconds(5), k -> "v3");

            assertThat(computed).isEqualTo("v3");
            assertThat(cache.size()).isEqualTo(2);
            assertThat(cache.get("k3")).contains("v3");
            assertThat(cache.get("k2")).contains("v2");
            assertThat(cache.get("k1")).isEmpty();
        }
    }

    @Test
    @DisplayName("PCL-CAC-05: Reports exact count from evictExpired and rejects negative TTL durations")
    void shouldReturnExactEvictedCountAndRejectNegativeTtl() {
        AtomicLong fakeClock = new AtomicLong(1_000_000L);
        try (InMemoryTtlCache<String, String> cache =
                new InMemoryTtlCache<>(5, Duration.ofMinutes(5), fakeClock::get)) {
            cache.put("k1", "v1", Duration.ofSeconds(5));
            cache.put("k2", "v2", Duration.ofSeconds(10));
            cache.put("k3", "v3", Duration.ofSeconds(30));

            fakeClock.addAndGet(Duration.ofSeconds(12).toNanos());
            assertThat(cache.evictExpired()).isEqualTo(2);
            assertThat(cache.evictExpired()).isZero();
            assertThat(cache.size()).isEqualTo(1);
            assertThat(cache.get("k3")).contains("v3");

            assertThatThrownBy(() -> cache.put("bad", "v", Duration.ofMillis(-1)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> cache.getOrCompute("bad", Duration.ofMillis(-1), k -> "v"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
