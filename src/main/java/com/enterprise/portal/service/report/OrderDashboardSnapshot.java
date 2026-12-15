package com.enterprise.portal.service.report;

import com.enterprise.portal.entity.mongo.OrderAuditLog;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Aggregated Backoffice dashboard snapshot assembled concurrently from MySQL, MongoDB, and Redis.
 */
public record OrderDashboardSnapshot(
        OrderSummaryReport orderSummary,
        List<OrderAuditLog> recentAuditLogs,
        Map<String, Long> redisCounters,
        boolean degraded,
        List<String> failedSources,
        Instant generatedAt) {
}
