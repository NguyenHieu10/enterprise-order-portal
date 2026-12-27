package com.enterprise.portal.observability;

import com.enterprise.portal.config.AsyncConfig;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * Custom Spring Boot Actuator {@link HealthIndicator} monitoring the saturation and lifecycle
 * of the bounded post-order asynchronous {@code ThreadPoolExecutor}.
 */
@Component("orderAsyncPool")
public class OrderAsyncPoolHealthIndicator implements HealthIndicator {

    public static final double DEGRADED_QUEUE_UTILIZATION_THRESHOLD = 0.90;
    public static final String STATUS_DEGRADED = "DEGRADED";

    private final ExecutorService orderAsyncExecutor;

    public OrderAsyncPoolHealthIndicator(
            @Qualifier(AsyncConfig.ORDER_ASYNC_EXECUTOR) ExecutorService orderAsyncExecutor) {
        this.orderAsyncExecutor = Objects.requireNonNull(orderAsyncExecutor, "orderAsyncExecutor must not be null");
    }

    @Override
    public Health health() {
        if (!(orderAsyncExecutor instanceof ThreadPoolExecutor pool)) {
            return Health.unknown()
                    .withDetail("reason", "Unsupported executor type: " + orderAsyncExecutor.getClass().getSimpleName())
                    .build();
        }

        int activeThreads = pool.getActiveCount();
        int poolSize = pool.getPoolSize();
        int corePoolSize = pool.getCorePoolSize();
        int maxPoolSize = pool.getMaximumPoolSize();
        int queueSize = pool.getQueue().size();
        int queueRemainingCapacity = pool.getQueue().remainingCapacity();
        // Dùng phép cộng long để tránh tràn int nếu hàng đợi không giới hạn (Integer.MAX_VALUE)
        long totalQueueCapacity = (long) queueSize + queueRemainingCapacity;
        double queueUtilizationRatio = totalQueueCapacity > 0L ? (double) queueSize / totalQueueCapacity : 0.0;
        double queueUtilizationPercent = Math.round(queueUtilizationRatio * 10000.0) / 100.0;

        Health.Builder builder;
        if (pool.isShutdown() || pool.isTerminated()) {
            builder = Health.down();
        } else if (totalQueueCapacity > 0L && queueUtilizationRatio >= DEGRADED_QUEUE_UTILIZATION_THRESHOLD) {
            builder = Health.status(STATUS_DEGRADED);
        } else {
            builder = Health.up();
        }

        return builder
                .withDetail("activeThreads", activeThreads)
                .withDetail("poolSize", poolSize)
                .withDetail("corePoolSize", corePoolSize)
                .withDetail("maxPoolSize", maxPoolSize)
                .withDetail("queueSize", queueSize)
                .withDetail("queueRemainingCapacity", queueRemainingCapacity)
                .withDetail("queueUtilizationPercent", queueUtilizationPercent)
                .build();
    }
}
