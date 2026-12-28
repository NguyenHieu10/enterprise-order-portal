package com.enterprise.portal.observability;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * Custom Spring Boot Actuator {@link HealthIndicator} inspecting {@code HikariDataSource}
 * saturation, active connections, and waiting threads via {@code HikariPoolMXBean}.
 */
@Component("hikariPool")
public class HikariPoolHealthIndicator implements HealthIndicator {

    public static final double DEGRADED_POOL_UTILIZATION_THRESHOLD = 0.90;
    public static final String STATUS_DEGRADED = "DEGRADED";

    private final DataSource dataSource;

    public HikariPoolHealthIndicator(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    @Override
    public Health health() {
        if (!(dataSource instanceof HikariDataSource hikari)) {
            return Health.unknown()
                    .withDetail("reason", "Unsupported DataSource type: " + dataSource.getClass().getSimpleName())
                    .build();
        }

        String poolName = hikari.getPoolName() != null ? hikari.getPoolName() : "unnamed-hikari-pool";
        if (hikari.isClosed()) {
            return Health.down()
                    .withDetail("poolName", poolName)
                    .build();
        }

        HikariPoolMXBean mxBean = hikari.getHikariPoolMXBean();
        if (mxBean == null) {
            return Health.up()
                    .withDetail("poolName", poolName)
                    .withDetail("initialized", false)
                    .withDetail("maxPoolSize", hikari.getMaximumPoolSize())
                    .build();
        }

        int activeConnections = mxBean.getActiveConnections();
        int idleConnections = mxBean.getIdleConnections();
        int totalConnections = mxBean.getTotalConnections();
        int threadsAwaitingConnection = mxBean.getThreadsAwaitingConnection();
        int maxPoolSize = hikari.getMaximumPoolSize();

        double utilizationRatio = maxPoolSize > 0 ? (double) activeConnections / maxPoolSize : 0.0;
        double poolUtilizationPercent = Math.round(utilizationRatio * 10000.0) / 100.0;

        // Cảnh báo sớm DEGRADED (HTTP 200) khi có luồng phải xếp hàng chờ kết nối hoặc mức dùng chạm ngưỡng >= 90%
        Health.Builder builder = (threadsAwaitingConnection > 0
                || utilizationRatio >= DEGRADED_POOL_UTILIZATION_THRESHOLD)
                ? Health.status(STATUS_DEGRADED)
                : Health.up();

        return builder
                .withDetail("poolName", poolName)
                .withDetail("activeConnections", activeConnections)
                .withDetail("idleConnections", idleConnections)
                .withDetail("totalConnections", totalConnections)
                .withDetail("threadsAwaitingConnection", threadsAwaitingConnection)
                .withDetail("maxPoolSize", maxPoolSize)
                .withDetail("poolUtilizationPercent", poolUtilizationPercent)
                .build();
    }
}
