package com.enterprise.portal.service;

import com.enterprise.portal.dto.request.OrderSearchRequest;
import com.enterprise.portal.dto.response.OrderResponse;
import com.enterprise.portal.dto.response.PageResponse;

/**
 * Read-side service contract for querying orders and their line items without N+1 queries.
 */
public interface OrderQueryService {

    PageResponse<OrderResponse> searchOrders(OrderSearchRequest request);

    OrderResponse getById(Long id);

    OrderResponse getByOrderCode(String orderCode);
}
