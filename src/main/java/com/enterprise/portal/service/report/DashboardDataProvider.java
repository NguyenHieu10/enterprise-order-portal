package com.enterprise.portal.service.report;

import com.enterprise.portal.entity.mongo.OrderAuditLog;
import java.util.List;
import java.util.Map;

/**
 * Data access port supplying dashboard slices from MySQL, MongoDB, and Redis.
 */
public interface DashboardDataProvider {

    OrderSummaryReport loadMysqlOrderSummary(int topN);

    List<OrderAuditLog> loadRecentMongoAuditLogs(int limit);

    Map<String, Long> loadRedisCounters();
}
