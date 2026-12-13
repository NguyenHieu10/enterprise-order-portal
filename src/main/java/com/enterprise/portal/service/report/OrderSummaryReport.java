package com.enterprise.portal.service.report;

import com.enterprise.portal.entity.mysql.OrderStatus;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Aggregated order report snapshot combining order counts, revenue breakdown, and top-selling products.
 */
public record OrderSummaryReport(
        long totalOrders,
        BigDecimal totalGrossRevenue,
        Map<OrderStatus, Long> orderCountByStatus,
        Map<OrderStatus, BigDecimal> revenueByStatus,
        List<ProductSalesStat> topSellingProducts) {
}
