package com.enterprise.portal.dto.response;

import java.math.BigDecimal;

/**
 * External REST representation of a single order line item.
 */
public record OrderItemResponse(
        Long id,
        Long productId,
        String productNameSnapshot,
        BigDecimal unitPrice,
        Integer quantity,
        BigDecimal subtotal) {
}
