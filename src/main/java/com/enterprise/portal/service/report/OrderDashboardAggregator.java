package com.enterprise.portal.service.report;

import com.enterprise.portal.config.AsyncConfig;
import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.entity.mysql.OrderStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Aggregates Backoffice dashboard metrics concurrently from MySQL, MongoDB, and Redis
 * using CompletableFuture with per-source timeouts and graceful fallbacks.
 */
@Service
public class OrderDashboardAggregator {

    public static final String SOURCE_MYSQL = "mysql";
    public static final String SOURCE_MONGODB = "mongodb";
    public static final String SOURCE_REDIS = "redis";

    private static final Logger log = LoggerFactory.getLogger(OrderDashboardAggregator.class);

    private final ExecutorService executor;
    private final DashboardDataProvider dataProvider;
    private final Duration defaultSourceTimeout;

    public OrderDashboardAggregator(
            @Qualifier(AsyncConfig.ORDER_ASYNC_EXECUTOR) ExecutorService executor,
            DashboardDataProvider dataProvider,
            @Value("${portal.dashboard.source-timeout-ms:1500}") long defaultSourceTimeoutMs) {
        if (executor == null) {
            throw new IllegalArgumentException("executor must not be null");
        }
        if (dataProvider == null) {
            throw new IllegalArgumentException("dataProvider must not be null");
        }
        if (defaultSourceTimeoutMs <= 0) {
            throw new IllegalArgumentException("defaultSourceTimeoutMs must be positive");
        }
        this.executor = executor;
        this.dataProvider = dataProvider;
        this.defaultSourceTimeout = Duration.ofMillis(defaultSourceTimeoutMs);
    }

    /**
     * Aggregates dashboard data using the default per-source timeout.
     */
    public OrderDashboardSnapshot aggregateDashboard(int topN, int auditLimit) {
        return aggregateDashboard(topN, auditLimit, this.defaultSourceTimeout);
    }

    /**
     * Loads MySQL summary, MongoDB audit logs, and Redis counters concurrently, applying
     * per-source timeouts and fallbacks so one slow or failing store never breaks the whole view.
     */
    public OrderDashboardSnapshot aggregateDashboard(int topN, int auditLimit, Duration sourceTimeout) {
        if (topN <= 0) {
            throw new IllegalArgumentException("topN must be positive");
        }
        if (auditLimit <= 0) {
            throw new IllegalArgumentException("auditLimit must be positive");
        }
        if (sourceTimeout == null || sourceTimeout.isZero() || sourceTimeout.isNegative()) {
            throw new IllegalArgumentException("sourceTimeout must be positive");
        }
        // dùng CopyOnWriteArrayList vì 3 nhánh CompletableFuture có thể ghi degraded đồng thời từ nhiều thread
        List<String> failedSources = new CopyOnWriteArrayList<>();
        CompletableFuture<OrderSummaryReport> mysqlFuture = executeWithFallback(
                SOURCE_MYSQL,
                () -> dataProvider.loadMysqlOrderSummary(topN),
                OrderDashboardAggregator::emptyOrderSummary,
                sourceTimeout,
                failedSources);
        CompletableFuture<List<OrderAuditLog>> mongoFuture = executeWithFallback(
                SOURCE_MONGODB,
                () -> {
                    List<OrderAuditLog> logs = dataProvider.loadRecentMongoAuditLogs(auditLimit);
                    // Copy bất biến ngay trong nhánh Future để dữ liệu chứa phần tử null chỉ degrade riêng nguồn này
                    return logs == null ? null : List.copyOf(logs);
                },
                List::of,
                sourceTimeout,
                failedSources);
        CompletableFuture<Map<String, Long>> redisFuture = executeWithFallback(
                SOURCE_REDIS,
                () -> {
                    Map<String, Long> counters = dataProvider.loadRedisCounters();
                    return counters == null ? null : Map.copyOf(counters);
                },
                Map::of,
                sourceTimeout,
                failedSources);
        CompletableFuture.allOf(mysqlFuture, mongoFuture, redisFuture).join();
        return new OrderDashboardSnapshot(
                mysqlFuture.join(),
                mongoFuture.join(),
                redisFuture.join(),
                !failedSources.isEmpty(),
                List.copyOf(failedSources),
                Instant.now());
    }

    static OrderSummaryReport emptyOrderSummary() {
        return new OrderSummaryReport(
                0L,
                BigDecimal.ZERO,
                Collections.unmodifiableMap(new EnumMap<>(OrderStatus.class)),
                Collections.unmodifiableMap(new EnumMap<>(OrderStatus.class)),
                List.of());
    }

    private <T> CompletableFuture<T> executeWithFallback(
            String sourceName,
            Supplier<T> supplier,
            Supplier<T> fallback,
            Duration timeout,
            List<String> failedSources) {
        // Chụp traceId ngay trên caller thread vì nhánh exceptionally/orTimeout có thể chạy trên thread khác không có MDC
        String traceId = MDC.get("traceId");
        Supplier<T> mdcSupplier = AsyncConfig.wrapSupplierWithMdc(supplier);
        try {
            return CompletableFuture.supplyAsync(mdcSupplier, this.executor)
                    .thenApply(result -> result != null ? result : fallback.get())
                    // Đặt timeout riêng trên từng Future để 1 nguồn chậm không hủy kết quả 2 nguồn còn lại
                    .orTimeout(timeout.toNanos(), TimeUnit.NANOSECONDS)
                    .exceptionally(ex -> {
                        Throwable rootCause = unwrapCause(ex);
                        log.warn("Dashboard source degraded: source={}, traceId={}, reason={}",
                                sourceName, traceId, rootCause.toString());
                        failedSources.add(sourceName);
                        return fallback.get();
                    });
        } catch (RejectedExecutionException ex) {
            log.warn("Dashboard task rejected by executor: source={}, traceId={}, reason={}",
                    sourceName, traceId, ex.getMessage());
            failedSources.add(sourceName);
            return CompletableFuture.completedFuture(fallback.get());
        }
    }

    private static Throwable unwrapCause(Throwable ex) {
        if (ex instanceof CompletionException && ex.getCause() != null) {
            return ex.getCause();
        }
        return ex;
    }
}
