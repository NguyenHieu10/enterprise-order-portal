package com.enterprise.portal.service.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.enterprise.portal.config.AsyncConfig;
import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.entity.mysql.OrderStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

/**
 * Unit and concurrency tests for {@link OrderDashboardAggregator}.
 */
class OrderDashboardAggregatorTest {

    @Test
    @DisplayName("Executes MySQL, MongoDB, and Redis queries concurrently faster than sequential execution")
    void shouldAggregateAllThreeSourcesConcurrently() {
        ThreadPoolExecutor pool = newTestPool();
        try {
            DashboardDataProvider provider = new DashboardDataProvider() {

                @Override
                public OrderSummaryReport loadMysqlOrderSummary(int topN) {
                    sleepQuietly(150);
                    return sampleSummary();
                }

                @Override
                public List<OrderAuditLog> loadRecentMongoAuditLogs(int limit) {
                    sleepQuietly(150);
                    return sampleAuditLogs();
                }

                @Override
                public Map<String, Long> loadRedisCounters() {
                    sleepQuietly(150);
                    return Map.of("pendingOrders", 3L);
                }
            };
            OrderDashboardAggregator aggregator = new OrderDashboardAggregator(pool, provider, 1500L);
            long start = System.nanoTime();
            OrderDashboardSnapshot snapshot = aggregator.aggregateDashboard(5, 10, Duration.ofSeconds(2));
            long end = System.nanoTime();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(end - start);
            assertTrue(elapsedMs < 380, "Expected parallel execution < 380ms, actual: " + elapsedMs + "ms");
            assertFalse(snapshot.degraded());
            assertTrue(snapshot.failedSources().isEmpty());
            assertEquals(5L, snapshot.orderSummary().totalOrders());
            assertEquals(1, snapshot.recentAuditLogs().size());
            assertEquals(3L, snapshot.redisCounters().get("pendingOrders"));
            assertNotNull(snapshot.generatedAt());
        } finally {
            AsyncConfig.shutdownGracefully(pool, Duration.ofSeconds(2));
        }
    }

    @Test
    @DisplayName("Falls back gracefully when one data source throws an exception without failing the dashboard")
    void shouldFallbackGracefullyOnSingleSourceException() {
        ThreadPoolExecutor pool = newTestPool();
        try {
            DashboardDataProvider provider = new DashboardDataProvider() {
                @Override
                public OrderSummaryReport loadMysqlOrderSummary(int topN) {
                    sleepQuietly(150);
                    return sampleSummary();
                }

                @Override
                public List<OrderAuditLog> loadRecentMongoAuditLogs(int limit) {
                    sleepQuietly(150);
                    throw new RuntimeException("Mongo connection refused");
                }

                @Override
                public Map<String, Long> loadRedisCounters() {
                    sleepQuietly(150);
                    return Map.of("pendingOrders", 3L);
                }
            };
            OrderDashboardAggregator aggregator = new OrderDashboardAggregator(pool, provider, 1500L);
            OrderDashboardSnapshot snapshot = aggregator.aggregateDashboard(5, 10, Duration.ofSeconds(2));
            assertTrue(snapshot.degraded());
            assertEquals(List.of(OrderDashboardAggregator.SOURCE_MONGODB), snapshot.failedSources());
            assertTrue(snapshot.recentAuditLogs().isEmpty());
            assertEquals(5L, snapshot.orderSummary().totalOrders());
            assertEquals(3L, snapshot.redisCounters().get("pendingOrders"));
        } finally {
            AsyncConfig.shutdownGracefully(pool, Duration.ofSeconds(2));
        }
    }

    @Test
    @DisplayName("Applies per-source timeout so a hanging store degrades independently")
    void shouldTimeoutHangingSourceIndependentlyWithoutCancellingFastSources() {
        ThreadPoolExecutor pool = newTestPool();
        try {
            DashboardDataProvider provider = new DashboardDataProvider() {

                @Override
                public OrderSummaryReport loadMysqlOrderSummary(int topN) {
                    sleepQuietly(20);
                    return sampleSummary();
                }

                @Override
                public List<OrderAuditLog> loadRecentMongoAuditLogs(int limit) {
                    sleepQuietly(20);
                    return sampleAuditLogs();
                }

                @Override
                public Map<String, Long> loadRedisCounters() {
                    sleepQuietly(2000);
                    return Map.of("pendingOrders", 99L);
                }
            };
            OrderDashboardAggregator aggregator = new OrderDashboardAggregator(pool, provider, 1500L);
            long start = System.nanoTime();
            OrderDashboardSnapshot snapshot = aggregator.aggregateDashboard(5, 10, Duration.ofMillis(150));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 600, "Expected per-source timeout to return quickly, actual: " + elapsedMs + "ms");
            assertTrue(snapshot.degraded());
            assertEquals(List.of(OrderDashboardAggregator.SOURCE_REDIS), snapshot.failedSources());
            assertTrue(snapshot.redisCounters().isEmpty());
            assertEquals(5L, snapshot.orderSummary().totalOrders());
            assertEquals(1, snapshot.recentAuditLogs().size());
        } finally {
            // Ngắt ngay luồng giả lập sleep(2000) vì CompletableFuture#orTimeout không interrupt worker thread
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Validates arguments, handles executor rejection, and returns deeply immutable snapshot")
    void shouldValidateArgumentsHandleRejectionAndReturnImmutableSnapshot() {
        ThreadPoolExecutor pool = newTestPool();
        try {
            DashboardDataProvider provider = new DashboardDataProvider() {

                @Override
                public OrderSummaryReport loadMysqlOrderSummary(int topN) {
                    sleepQuietly(20);
                    return sampleSummary();
                }

                @Override
                public List<OrderAuditLog> loadRecentMongoAuditLogs(int limit) {
                    sleepQuietly(20);
                    return sampleAuditLogs();
                }

                @Override
                public Map<String, Long> loadRedisCounters() {
                    sleepQuietly(20);
                    return Map.of("pendingOrders", 99L);
                }
            };
            OrderDashboardAggregator aggregator = new OrderDashboardAggregator(pool, provider, 1500L);
            // Validate arguments
            assertThrows(IllegalArgumentException.class, () -> aggregator.aggregateDashboard(0, 10));
            assertThrows(IllegalArgumentException.class, () -> aggregator.aggregateDashboard(5, 0));
            assertThrows(IllegalArgumentException.class, () -> aggregator.aggregateDashboard(5, 10, null));
            assertThrows(IllegalArgumentException.class, () -> aggregator.aggregateDashboard(5, 10, Duration.ZERO));
            assertThrows(IllegalArgumentException.class, () -> aggregator.aggregateDashboard(5, 10, Duration.ofMillis(-1)));
            // Successful snapshot: verify immutability
            OrderDashboardSnapshot successfulSnapshot = aggregator.aggregateDashboard(5, 10);
            assertThrows(UnsupportedOperationException.class, () -> successfulSnapshot.recentAuditLogs().add(sampleAuditLogs().get(0)));
            assertThrows(UnsupportedOperationException.class, () -> successfulSnapshot.redisCounters().put("newCounter", 1L));
            assertThrows(UnsupportedOperationException.class, () -> successfulSnapshot.failedSources().add("newSource"));
            // Phòng thủ provider trả null và Map chứa value null (chỉ degrade riêng Redis)
            DashboardDataProvider nullProvider = new DashboardDataProvider() {
                @Override
                public OrderSummaryReport loadMysqlOrderSummary(int topN) {
                    return null;
                }

                @Override
                public List<OrderAuditLog> loadRecentMongoAuditLogs(int limit) {
                    return null;
                }

                @Override
                public Map<String, Long> loadRedisCounters() {
                    Map<String, Long> dirtyMap = new HashMap<>();
                    dirtyMap.put("expiredKey", null);
                    return dirtyMap;
                }
            };
            OrderDashboardAggregator nullSafeAggregator = new OrderDashboardAggregator(pool, nullProvider, 1500L);
            OrderDashboardSnapshot nullSafeSnapshot = nullSafeAggregator.aggregateDashboard(5, 10);
            assertEquals(0L, nullSafeSnapshot.orderSummary().totalOrders());
            assertTrue(nullSafeSnapshot.recentAuditLogs().isEmpty());
            assertTrue(nullSafeSnapshot.redisCounters().isEmpty());
            assertTrue(nullSafeSnapshot.degraded());
            assertEquals(List.of(OrderDashboardAggregator.SOURCE_REDIS), nullSafeSnapshot.failedSources());

            // Executor rejection
            pool.shutdownNow();
            OrderDashboardSnapshot rejectedSnapshot = aggregator.aggregateDashboard(5, 10);
            assertTrue(rejectedSnapshot.degraded());
            assertEquals(3, rejectedSnapshot.failedSources().size());
            assertTrue(rejectedSnapshot.failedSources().contains(OrderDashboardAggregator.SOURCE_MYSQL));
            assertTrue(rejectedSnapshot.failedSources().contains(OrderDashboardAggregator.SOURCE_MONGODB));
            assertTrue(rejectedSnapshot.failedSources().contains(OrderDashboardAggregator.SOURCE_REDIS));
            assertTrue(rejectedSnapshot.recentAuditLogs().isEmpty());
            assertTrue(rejectedSnapshot.redisCounters().isEmpty());
            assertEquals(0L, rejectedSnapshot.orderSummary().totalOrders());
        } finally {
            AsyncConfig.shutdownGracefully(pool, Duration.ofSeconds(2));
        }
    }

    @Test
    @DisplayName("Propagates SLF4J MDC traceId to all parallel worker threads and cleans up after completion")
    void shouldPropagateAndCleanUpMdcAcrossParallelWorkers() {
        ThreadPoolExecutor pool = newTestPool();
        try {
            Map<String, String> capturedTraces = new ConcurrentHashMap<>();
            Map<String, String> capturedThreads = new ConcurrentHashMap<>();

            DashboardDataProvider provider = new DashboardDataProvider() {
                @Override
                public OrderSummaryReport loadMysqlOrderSummary(int topN) {
                    capturedTraces.put(
                            OrderDashboardAggregator.SOURCE_MYSQL,
                            String.valueOf(MDC.get("traceId")));
                    capturedThreads.put(
                            OrderDashboardAggregator.SOURCE_MYSQL,
                            Thread.currentThread().getName());
                    sleepQuietly(50);
                    return sampleSummary();
                }

                @Override
                public List<OrderAuditLog> loadRecentMongoAuditLogs(int auditLimit) {
                    capturedTraces.put(
                            OrderDashboardAggregator.SOURCE_MONGODB,
                            String.valueOf(MDC.get("traceId")));
                    capturedThreads.put(
                            OrderDashboardAggregator.SOURCE_MONGODB,
                            Thread.currentThread().getName());
                    sleepQuietly(50);
                    return sampleAuditLogs();
                }

                @Override
                public Map<String, Long> loadRedisCounters() {
                    capturedTraces.put(
                            OrderDashboardAggregator.SOURCE_REDIS,
                            String.valueOf(MDC.get("traceId")));
                    capturedThreads.put(
                            OrderDashboardAggregator.SOURCE_REDIS,
                            Thread.currentThread().getName());
                    sleepQuietly(50);
                    return Map.of("pendingOrders", 3L);
                }
            };
            OrderDashboardAggregator aggregator = new OrderDashboardAggregator(pool, provider, 1500L);
            // Pass 1: Caller has traceId
            MDC.put("traceId", "trace-dash-2026");
            aggregator.aggregateDashboard(5, 10);
            assertEquals("trace-dash-2026", MDC.get("traceId"));
            assertEquals("trace-dash-2026", capturedTraces.get(OrderDashboardAggregator.SOURCE_MYSQL));
            assertEquals("trace-dash-2026", capturedTraces.get(OrderDashboardAggregator.SOURCE_MONGODB));
            assertEquals("trace-dash-2026", capturedTraces.get(OrderDashboardAggregator.SOURCE_REDIS));
            assertTrue(capturedThreads.values().stream().allMatch(name -> name.startsWith("portal-dash-")));
            // Pass 2: Caller has no traceId
            capturedTraces.clear();
            capturedThreads.clear();
            MDC.clear();
            aggregator.aggregateDashboard(5, 10);
            assertNull(MDC.get("traceId"));
            assertEquals("null", capturedTraces.get(OrderDashboardAggregator.SOURCE_MYSQL));
            assertEquals("null", capturedTraces.get(OrderDashboardAggregator.SOURCE_MONGODB));
            assertEquals("null", capturedTraces.get(OrderDashboardAggregator.SOURCE_REDIS));
            assertTrue(capturedThreads.values().stream().allMatch(name -> name.startsWith("portal-dash-")));
        } finally {
            MDC.clear();
            AsyncConfig.shutdownGracefully(pool, Duration.ofSeconds(2));
        }
    }

    private static ThreadPoolExecutor newTestPool() {
        return AsyncConfig.createOrderAsyncExecutor(
                4, 4, 8, Duration.ofSeconds(30), "portal-dash", new ThreadPoolExecutor.AbortPolicy());
    }

    private static OrderSummaryReport sampleSummary() {
        Map<OrderStatus, Long> counts = new EnumMap<>(OrderStatus.class);
        counts.put(OrderStatus.CONFIRMED, 5L);
        Map<OrderStatus, BigDecimal> revenues = new EnumMap<>(OrderStatus.class);
        revenues.put(OrderStatus.CONFIRMED, new BigDecimal("5000000.00"));
        return new OrderSummaryReport(
                5L,
                new BigDecimal("5000000.00"),
                Collections.unmodifiableMap(counts),
                Collections.unmodifiableMap(revenues),
                List.of(new ProductSalesStat(1L, "Laptop", 5, new BigDecimal("5000000.00"))));
    }

    private static List<OrderAuditLog> sampleAuditLogs() {
        return List.of(OrderAuditLog.builder()
                .id("audit-1")
                .orderId(101L)
                .orderCode("ORD-20261215-000101")
                .action("ORDER_CREATED")
                .traceId("trace-101")
                .createdAt(Instant.now())
                .build());
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
