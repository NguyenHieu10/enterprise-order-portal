package com.enterprise.portal.dto.response;

import com.enterprise.portal.entity.mysql.ProductStatus;
import java.math.BigDecimal;

/**
 * Lightweight read-only projection of a catalog product selected directly via JPQL constructor expression.
 */
public record ProductCatalogProjection(
        Long id,
        String sku,
        String name,
        String category,
        BigDecimal price,
        Integer stock,
        ProductStatus status) {
}
