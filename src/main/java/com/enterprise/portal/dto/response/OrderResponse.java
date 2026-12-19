package com.enterprise.portal.dto.response;

import com.enterprise.portal.entity.mysql.OrderStatus;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * External REST representation of an order together with its initialized line items.
 */
public record OrderResponse(
        Long id,
        String orderCode,
        Long customerId,
        String customerName,
        OrderStatus status,
        BigDecimal totalAmount,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        List<OrderItemResponse> items) {
}
