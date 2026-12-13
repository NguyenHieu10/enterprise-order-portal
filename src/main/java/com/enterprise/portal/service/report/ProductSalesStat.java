package com.enterprise.portal.service.report;

import java.math.BigDecimal;

/**
 * Aggregated sales metrics for a single product across non-cancelled orders.
 */
public record ProductSalesStat(
        Long productId,
        String productName,
        int totalQuantitySold,
        BigDecimal totalRevenue) {
}
