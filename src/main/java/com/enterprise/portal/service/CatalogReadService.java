package com.enterprise.portal.service;

import com.enterprise.portal.dto.response.OrderStatusSummaryProjection;
import com.enterprise.portal.dto.response.PageResponse;
import com.enterprise.portal.dto.response.ProductCatalogProjection;
import com.enterprise.portal.entity.mysql.ProductStatus;
import java.util.List;

/**
 * Read-only query service leveraging JPQL DTO projections to bypass Hibernate entity management overhead.
 */
public interface CatalogReadService {

    PageResponse<ProductCatalogProjection> findCatalogByCategoryAndStatus(
            String category,
            ProductStatus status,
            int page,
            int size);

    List<OrderStatusSummaryProjection> summarizeActiveOrdersByStatus();
}
