package com.enterprise.portal.repository.mysql;

import com.enterprise.portal.dto.request.OrderSearchRequest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

/**
 * Custom JPA repository fragment implementing Step 1 of Two-Step Pagination for {@code orders}.
 */
public interface OrderRepositoryCustom {

    /**
     * Queries only matching order IDs with SQL pagination and dynamic filters aligned with
     * {@code idx_orders_customer_status_created}.
     */
    Page<Long> findOrderIds(OrderSearchRequest request, Pageable pageable);
}
