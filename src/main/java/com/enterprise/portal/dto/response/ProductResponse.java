package com.enterprise.portal.dto.response;

import com.enterprise.portal.entity.mysql.ProductStatus;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * External REST representation of a catalog product.
 */
public record ProductResponse(
        Long id,
        String sku,
        String name,
        String category,
        BigDecimal price,
        Integer stock,
        ProductStatus status,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {
}
