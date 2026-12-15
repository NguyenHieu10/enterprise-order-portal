package com.enterprise.portal.config;

import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.event.OrderAuditWriter;
import com.enterprise.portal.event.OrderNotificationSender;
import com.enterprise.portal.service.report.DashboardDataProvider;
import com.enterprise.portal.service.report.OrderSummaryReport;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * Configures bounded asynchronous execution for post-order background tasks
 * with MDC propagation and graceful shutdown.
 */
@Configuration
@EnableAsync
public class AsyncConfig {

    public static final String ORDER_ASYNC_EXECUTOR = "orderAsyncExecutor";

    private static final Logger log = LoggerFactory.getLogger(AsyncConfig.class);

    private final int corePoolSize;
    private final int maxPoolSize;
    private final int queueCapacity;
    private final Duration keepAliveTime;
    private final Duration shutdownTimeout;

    private volatile ExecutorService managedOrderExecutor;

    public AsyncConfig(
            @Value("${portal.async.core-pool-size:4}") int corePoolSize,
            @Value("${portal.async.max-pool-size:8}") int maxPoolSize,
            @Value("${portal.async.queue-capacity:100}") int queueCapacity,
            @Value("${portal.async.keep-alive-seconds:60}") long keepAliveSeconds,
            @Value("${portal.async.shutdown-timeout-seconds:15}") long shutdownTimeoutSeconds) {
        if (shutdownTimeoutSeconds <= 0) {
            throw new IllegalArgumentException("shutdownTimeoutSeconds must be positive");
        }
        this.corePoolSize = corePoolSize;
        this.maxPoolSize = maxPoolSize;
        this.queueCapacity = queueCapacity;
        this.keepAliveTime = Duration.ofSeconds(keepAliveSeconds);
        this.shutdownTimeout = Duration.ofSeconds(shutdownTimeoutSeconds);
    }

    // Tắt inferred shutdown() mặc định của Spring để @PreDestroy toàn quyền đóng 2 pha có awaitTermination
    @Bean(name = ORDER_ASYNC_EXECUTOR, destroyMethod = "")
    public ExecutorService orderAsyncExecutor() {
        RejectedExecutionHandler callerRuns = new ThreadPoolExecutor.CallerRunsPolicy();
        RejectedExecutionHandler loggingCallerRuns = (task, executor) -> {
            if (executor.isShutdown()) {
                log.error("Order async pool is already shut down, dropping rejected task");
                return;
            }
            log.warn(
                    "Order async pool saturated, falling back to CallerRunsPolicy: poolSize={}, activeCount={}, queueSize={}",
                    executor.getPoolSize(), executor.getActiveCount(), executor.getQueue().size());
            callerRuns.rejectedExecution(task, executor);
        };
        this.managedOrderExecutor = createOrderAsyncExecutor(
                corePoolSize,
                maxPoolSize,
                queueCapacity,
                keepAliveTime,
                "portal-async",
                loggingCallerRuns);
        return this.managedOrderExecutor;
    }

    @Bean
    @ConditionalOnMissingBean(OrderAuditWriter.class)
    public OrderAuditWriter defaultOrderAuditWriter() {
        return event -> log.info("Audit event recorded: orderId={}, orderCode={}, traceId={}",
                event.orderId(), event.orderCode(), event.traceId());
    }

    @Bean
    @ConditionalOnMissingBean(OrderNotificationSender.class)
    public OrderNotificationSender defaultOrderNotificationSender() {
        return event -> log.info("Order confirmation queued: orderId={}, orderCode={}, customerId={}, traceId={}",
                event.orderId(), event.orderCode(), event.customerId(), event.traceId());
    }

    @Bean
    @ConditionalOnMissingBean(DashboardDataProvider.class)
    public DashboardDataProvider defaultDashboardDataProvider() {
        return new DashboardDataProvider() {
            @Override
            public OrderSummaryReport loadMysqlOrderSummary(int topN) {
                return new OrderSummaryReport(
                        0L,
                        BigDecimal.ZERO,
                        Collections.unmodifiableMap(new EnumMap<>(OrderStatus.class)),
                        Collections.unmodifiableMap(new EnumMap<>(OrderStatus.class)),
                        List.of());
            }

            @Override
            public List<OrderAuditLog> loadRecentMongoAuditLogs(int limit) {
                return List.of();
            }

            @Override
            public Map<String, Long> loadRedisCounters() {
                return Map.of();
            }
        };
    }

    /**
     * Builds a bounded {@link ThreadPoolExecutor} with named worker threads and an explicit rejection policy.
     */
    public static ThreadPoolExecutor createOrderAsyncExecutor(
            int corePoolSize,
            int maxPoolSize,
            int queueCapacity,
            Duration keepAliveTime,
            String threadNamePrefix,
            RejectedExecutionHandler rejectedHandler) {
        if (corePoolSize <= 0) {
            throw new IllegalArgumentException("corePoolSize must be positive");
        }
        if (maxPoolSize < corePoolSize) {
            throw new IllegalArgumentException("maxPoolSize must be >= corePoolSize");
        }
        if (queueCapacity <= 0) {
            throw new IllegalArgumentException("queueCapacity must be positive");
        }
        if (keepAliveTime == null || keepAliveTime.isNegative()) {
            throw new IllegalArgumentException("keepAliveTime must be non-null and >= 0");
        }
        if (threadNamePrefix == null || threadNamePrefix.isBlank()) {
            throw new IllegalArgumentException("threadNamePrefix must not be null or blank");
        }
        if (rejectedHandler == null) {
            throw new IllegalArgumentException("rejectedHandler must not be null");
        }

        String normalizedPrefix = threadNamePrefix.strip();
        BlockingQueue<Runnable> workQueue = new ArrayBlockingQueue<>(queueCapacity);
        AtomicInteger threadCounter = new AtomicInteger(1);
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, normalizedPrefix + "-" + threadCounter.getAndIncrement());
            // Giữ non-daemon để quá trình graceful shutdown chờ tác vụ đang dở tay chạy xong
            thread.setDaemon(false);
            return thread;
        };

        return new ThreadPoolExecutor(
                corePoolSize,
                maxPoolSize,
                keepAliveTime.toMillis(),
                TimeUnit.MILLISECONDS,
                workQueue,
                threadFactory,
                rejectedHandler);
    }

    /**
     * Wraps a task so SLF4J MDC context from the submitting thread is propagated to the worker thread
     * and cleaned up reliably after execution.
     */
    public static Runnable wrapWithMdc(Runnable task) {
        if (task == null) {
            throw new IllegalArgumentException("task must not be null");
        }
        Supplier<Void> wrapped = wrapSupplierWithMdc(() -> {
            task.run();
            return null;
        });
        return wrapped::get;
    }

    /**
     * Wraps a {@link Supplier} so SLF4J MDC context from the submitting thread is propagated to the
     * worker thread and restored reliably after execution.
     */
    public static <T> Supplier<T> wrapSupplierWithMdc(Supplier<T> supplier) {
        if (supplier == null) {
            throw new IllegalArgumentException("supplier must not be null");
        }
        // Chụp MDC ngay trên luồng gọi trước khi đẩy task sang worker thread
        Map<String, String> callerContext = MDC.getCopyOfContextMap();
        return () -> {
            Map<String, String> previousContext = MDC.getCopyOfContextMap();
            if (callerContext != null) {
                MDC.setContextMap(callerContext);
            } else {
                MDC.clear();
            }
            try {
                return supplier.get();
            } finally {
                // Khôi phục previousContext để không xóa nhầm traceId nếu CallerRunsPolicy chạy trên chính HTTP thread
                if (previousContext != null) {
                    MDC.setContextMap(previousContext);
                } else {
                    MDC.clear();
                }
            }
        };
    }

    /**
     * Performs a two-phase graceful shutdown: stop accepting new tasks, await in-flight completion,
     * then force-cancel remaining work if timeout expires.
     */
    public static boolean shutdownGracefully(ExecutorService executor, Duration awaitTimeout) {
        if (executor == null) {
            return true;
        }
        if (awaitTimeout == null || awaitTimeout.isZero() || awaitTimeout.isNegative()) {
            throw new IllegalArgumentException("awaitTimeout must be positive");
        }
        executor.shutdown();
        try {
            if (executor.awaitTermination(awaitTimeout.toNanos(), TimeUnit.NANOSECONDS)) {
                return true;
            }
            log.warn("Executor did not terminate within {} ms, forcing shutdownNow()", awaitTimeout.toMillis());
            executor.shutdownNow();
            return false;
        } catch (InterruptedException ex) {
            executor.shutdownNow();
            // Khôi phục cờ ngắt để không nuốt tín hiệu dừng từ JVM/Container
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @PreDestroy
    void onShutdown() {
        if (this.managedOrderExecutor != null) {
            shutdownGracefully(this.managedOrderExecutor, this.shutdownTimeout);
        }
    }
}
