package com.enterprise.portal.service;

import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.response.OrderResponse;

/**
 * Transactional order command service handling high-concurrency order placement.
 */
public interface OrderService {

    /**
     * Places a new order using the default production strategy ({@link StockDeductionStrategy#ATOMIC_CONDITIONAL_UPDATE}).
     */
    OrderResponse placeOrder(PlaceOrderRequest request, Long customerId, String customerName);

    /**
     * Places a new order using an explicit concurrency control strategy for comparison and verification.
     */
    OrderResponse placeOrder(
            PlaceOrderRequest request,
            Long customerId,
            String customerName,
            StockDeductionStrategy strategy);
}
