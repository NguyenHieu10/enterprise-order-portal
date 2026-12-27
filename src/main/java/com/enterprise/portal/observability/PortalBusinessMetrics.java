package com.enterprise.portal.observability;

import com.enterprise.portal.config.AsyncConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * Registers domain-specific Micrometer counters and thread-pool gauges exposed via
 * {@code /actuator/metrics} for operational visibility.
 */
@Component
public class PortalBusinessMetrics {

    public static final String METRIC_ORDERS_PLACED = "portal.orders.placed";
    public static final String METRIC_ORDERS_CANCELLED = "portal.orders.cancelled";
    public static final String METRIC_ASYNC_QUEUE_SIZE = "portal.async.order.queue.size";
    public static final String METRIC_ASYNC_ACTIVE_THREADS = "portal.async.order.active.threads";

    private final Counter ordersPlacedCounter;
    private final Counter ordersCancelledCounter;
    // Giữ strong reference tới ThreadPoolExecutor để Micrometer WeakReference Gauge không bao giờ bị GC trả NaN
    private final ThreadPoolExecutor orderAsyncPool;

    public PortalBusinessMetrics(
            MeterRegistry meterRegistry,
            @Qualifier(AsyncConfig.ORDER_ASYNC_EXECUTOR) ExecutorService orderAsyncExecutor) {
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        Objects.requireNonNull(orderAsyncExecutor, "orderAsyncExecutor must not be null");
        this.ordersPlacedCounter = Counter.builder(METRIC_ORDERS_PLACED)
                .description("Total number of orders successfully committed to MySQL")
                .tag("channel", "api")
                .register(meterRegistry);
        this.ordersCancelledCounter = Counter.builder(METRIC_ORDERS_CANCELLED)
                .description("Total number of orders cancelled with atomic stock restoration")
                .register(meterRegistry);

        if (orderAsyncExecutor instanceof ThreadPoolExecutor pool) {
            this.orderAsyncPool = pool;
            Gauge.builder(METRIC_ASYNC_QUEUE_SIZE, this.orderAsyncPool, executor -> executor.getQueue().size())
                    .description("Current number of queued post-order async tasks")
                    .register(meterRegistry);
            Gauge.builder(METRIC_ASYNC_ACTIVE_THREADS, this.orderAsyncPool, ThreadPoolExecutor::getActiveCount)
                    .description("Current number of active threads in the post-order async executor")
                    .register(meterRegistry);
        } else {
            this.orderAsyncPool = null;
        }
    }

    public void recordOrderPlaced() {
        ordersPlacedCounter.increment();
    }

    public void recordOrderCancelled() {
        ordersCancelledCounter.increment();
    }
}
