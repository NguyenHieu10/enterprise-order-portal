package com.enterprise.portal.dto.response;

import com.enterprise.portal.entity.mysql.OrderStatus;
import java.math.BigDecimal;

/**
 * Aggregated order count and gross revenue per {@link OrderStatus} computed directly in MySQL.
 */
public record OrderStatusSummaryProjection(
        OrderStatus status,
        long orderCount,
        BigDecimal totalRevenue) {
}
