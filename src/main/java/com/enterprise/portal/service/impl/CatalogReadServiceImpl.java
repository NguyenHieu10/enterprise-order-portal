package com.enterprise.portal.service.impl;

import com.enterprise.portal.dto.response.OrderStatusSummaryProjection;
import com.enterprise.portal.dto.response.PageResponse;
import com.enterprise.portal.dto.response.ProductCatalogProjection;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.OrderRepository;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.service.CatalogReadService;
import java.util.List;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Default {@link CatalogReadService} executing read-only DTO projection queries directly against MySQL.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CatalogReadServiceImpl implements CatalogReadService {

    private static final int MAX_PAGE_SIZE = 100;

    private final ProductRepository productRepository;
    private final OrderRepository orderRepository;

    @Override
    public PageResponse<ProductCatalogProjection> findCatalogByCategoryAndStatus(
            String category,
            ProductStatus status,
            int page,
            int size) {
        if (category == null || category.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "category must not be blank");
        }
        if (status == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "status must not be null");
        }

        String normalizedCategory = category.strip().toUpperCase(Locale.ROOT);
        int normalizedPage = Math.max(0, page);
        int normalizedSize = Math.min(MAX_PAGE_SIZE, Math.max(1, size));

        Page<ProductCatalogProjection> result = productRepository.findCatalogProjectionByCategoryAndStatus(
                normalizedCategory,
                status,
                PageRequest.of(normalizedPage, normalizedSize));
        return PageResponse.from(result);
    }

    @Override
    public List<OrderStatusSummaryProjection> summarizeActiveOrdersByStatus() {
        return List.copyOf(orderRepository.summarizeOrdersByStatus(OrderStatus.CANCELLED));
    }
}
