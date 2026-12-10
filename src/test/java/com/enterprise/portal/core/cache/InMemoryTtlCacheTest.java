package com.enterprise.portal.core.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit and concurrency tests for {@link InMemoryTtlCache}.
 */
class InMemoryTtlCacheTest {

    @Test
    @DisplayName("Stores, retrieves, evicts, clears entries, and rejects invalid arguments")
    void shouldSupportBasicOperationsAndValidateArguments() {
        assertThrows(IllegalArgumentException.class, () -> new InMemoryTtlCache<>(0, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new InMemoryTtlCache<>(10, null));
        assertThrows(IllegalArgumentException.class, () -> new InMemoryTtlCache<>(10, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new InMemoryTtlCache<>(10, Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> new InMemoryTtlCache<>(10, Duration.ofSeconds(1), null));

        try (InMemoryTtlCache<String, String> cache = new InMemoryTtlCache<>(10, Duration.ofMinutes(1))) {
            assertThrows(IllegalArgumentException.class,
                    () -> cache.getOrCompute(null, Duration.ofSeconds(10), k -> "v"));
            assertThrows(IllegalArgumentException.class, () -> cache.getOrCompute("k1", Duration.ZERO, k -> "v"));
            assertThrows(IllegalArgumentException.class, () -> cache.getOrCompute("k1", Duration.ofSeconds(10), null));

            cache.put("k1", "v1", Duration.ofSeconds(30));
            assertEquals(Optional.of("v1"), cache.get("k1"));
            assertEquals(1, cache.size());

            cache.evict("k1");
            assertEquals(Optional.empty(), cache.get("k1"));
            assertEquals(0, cache.size());

            cache.put("k1", "v1", Duration.ofSeconds(30));
            cache.put("k2", "v2", Duration.ofSeconds(30));
            cache.clear();
            assertEquals(0, cache.size());

            assertThrows(IllegalArgumentException.class, () -> cache.put(null, "v1", Duration.ofSeconds(10)));
            assertThrows(IllegalArgumentException.class, () -> cache.put("k1", null, Duration.ofSeconds(10)));
            assertThrows(IllegalArgumentException.class, () -> cache.put("k1", "v1", Duration.ZERO));
            assertThrows(IllegalArgumentException.class, () -> cache.get(null));
            assertThrows(IllegalArgumentException.class, () -> cache.evict(null));
        }
    }

    @Test
    @DisplayName("Lazily evicts expired entries using controllable monotonic clock")
    void shouldLazilyEvictExpiredEntryOnRead() {
        AtomicLong fakeClock = new AtomicLong(1_000_000L);
        try (InMemoryTtlCache<String, String> cache = new InMemoryTtlCache<>(10, Duration.ofHours(1), fakeClock::get)) {
            cache.put("session", "token-123", Duration.ofSeconds(5));

            fakeClock.addAndGet(Duration.ofSeconds(4).toNanos());
            assertEquals(Optional.of("token-123"), cache.get("session"));

            fakeClock.addAndGet(Duration.ofSeconds(1).toNanos());
            assertEquals(Optional.empty(), cache.get("session"));
            assertEquals(0, cache.size());
        }
    }

    @Test
    @DisplayName("Background daemon cleaner proactively removes expired entries")
    void shouldProactivelyRemoveExpiredEntriesViaScheduledCleanup() throws InterruptedException {
        try (InMemoryTtlCache<String, String> cache = new InMemoryTtlCache<>(10, Duration.ofMillis(20))) {
            cache.put("temp", "value", Duration.ofMillis(40));
            long deadline = System.nanoTime() + Duration.ofSeconds(1).toNanos();
            while (cache.rawSize() > 0 && System.nanoTime() - deadline < 0L) {
                Thread.sleep(15);
            }
            assertEquals(0, cache.rawSize());
        }
    }

    @Test
    @DisplayName("getOrCompute loads once per key, reloads after expiry, and skips caching null")
    void shouldComputeAtomicallyAndNotCacheNullValues() {
        AtomicLong fakeClock = new AtomicLong(1_000_000L);
        AtomicInteger loaderCalls = new AtomicInteger(0);

        try (InMemoryTtlCache<String, String> cache = new InMemoryTtlCache<>(10, Duration.ofHours(1), fakeClock::get)) {
            String first = cache.getOrCompute("p1", Duration.ofSeconds(10), k -> {
                loaderCalls.incrementAndGet();
                return "ThinkPad";
            });
            String second = cache.getOrCompute("p1", Duration.ofSeconds(10), k -> {
                loaderCalls.incrementAndGet();
                return "ShouldNotRun";
            });
            assertEquals("ThinkPad", first);
            assertEquals("ThinkPad", second);
            assertEquals(1, loaderCalls.get());

            fakeClock.addAndGet(Duration.ofSeconds(10).toNanos());
            String reloaded = cache.getOrCompute("p1", Duration.ofSeconds(10), k -> {
                loaderCalls.incrementAndGet();
                return "ThinkPad-v2";
            });
            assertEquals("ThinkPad-v2", reloaded);
            assertEquals(2, loaderCalls.get());

            assertNull(cache.getOrCompute("missing", Duration.ofSeconds(10), k -> {
                loaderCalls.incrementAndGet();
                return null;
            }));
            assertNull(cache.getOrCompute("missing", Duration.ofSeconds(10), k -> {
                loaderCalls.incrementAndGet();
                return null;
            }));
            assertEquals(4, loaderCalls.get());
            assertEquals(Optional.empty(), cache.get("missing"));
        }
    }

    @Test
    @DisplayName("Enforces maxSize bound to prevent unbounded heap growth")
    void shouldEnforceMaxSizeCapacityLimit() {
        AtomicLong fakeClock = new AtomicLong(1_000_000L);
        try (InMemoryTtlCache<String, String> cache = new InMemoryTtlCache<>(3, Duration.ofHours(1), fakeClock::get)) {
            cache.put("k1", "v1", Duration.ofSeconds(10));
            cache.put("k2", "v2", Duration.ofSeconds(20));
            cache.put("k3", "v3", Duration.ofSeconds(30));
            cache.put("k4", "v4", Duration.ofSeconds(40));
            cache.put("k5", "v5", Duration.ofSeconds(50));

            assertEquals(3, cache.size());
            assertEquals(Optional.empty(), cache.get("k1"));
            assertEquals(Optional.empty(), cache.get("k2"));
            assertEquals(Optional.of("v3"), cache.get("k3"));
            assertEquals(Optional.of("v4"), cache.get("k4"));
            assertEquals(Optional.of("v5"), cache.get("k5"));
        }
    }

    @Test
    @DisplayName("Remains thread-safe under concurrent put, get, evict, and getOrCompute load")
    void shouldBeThreadSafeUnderHighConcurrency() throws Exception {
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try (InMemoryTtlCache<String, String> cache = new InMemoryTtlCache<>(5, Duration.ofMillis(50))) {
            // Concurrent cold-key miss must invoke loader exactly once.
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger loaderCalls = new AtomicInteger(0);
            List<Future<String>> futures = new ArrayList<>();

            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return cache.getOrCompute("hot-key", Duration.ofSeconds(10), k -> {
                        loaderCalls.incrementAndGet();
                        return "computed-value";
                    });
                }));
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (Future<String> future : futures) {
                assertEquals("computed-value", future.get(5, TimeUnit.SECONDS));
            }
            assertEquals(1, loaderCalls.get());

            // Mixed operations across 15 keys with maxSize=5 exercise concurrent overflow eviction.
            List<Future<?>> mixedFutures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int workerId = t;
                mixedFutures.add(pool.submit(() -> {
                    for (int i = 0; i < 100; i++) {
                        String key = "key-" + ((workerId + i) % 15);
                        cache.put(key, "val-" + i, Duration.ofMillis(50));
                        cache.get(key);
                        cache.getOrCompute(key, Duration.ofMillis(50), k -> "loaded-" + k);
                        if (i % 10 == 0) {
                            cache.evict(key);
                        }
                        if (i % 25 == 0) {
                            cache.evictExpired();
                        }
                    }
                }));
            }
            for (Future<?> future : mixedFutures) {
                future.get(10, TimeUnit.SECONDS);
            }
            assertTrue(cache.size() <= 5);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("close() is idempotent, clears entries, and rejects subsequent writes")
    void shouldCloseIdempotentlyAndRejectWritesAfterClose() {
        InMemoryTtlCache<String, String> cache = new InMemoryTtlCache<>(10, Duration.ofMinutes(1));
        cache.put("k1", "v1", Duration.ofSeconds(30));

        cache.close();
        cache.close();

        assertEquals(0, cache.size());
        assertThrows(IllegalStateException.class, () -> cache.put("k2", "v2", Duration.ofSeconds(10)));
        assertThrows(IllegalStateException.class, () -> cache.getOrCompute("k2", Duration.ofSeconds(10), k -> "v2"));
    }
}
