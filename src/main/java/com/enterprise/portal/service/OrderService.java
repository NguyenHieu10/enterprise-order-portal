package com.enterprise.portal.service;

import com.enterprise.portal.dto.request.CancelOrderRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.request.UpdateOrderStatusRequest;
import com.enterprise.portal.dto.response.OrderResponse;

/**
 * Transactional order command service handling order placement, status transitions, and atomic cancellation.
 */
public interface OrderService {

    /**
     * Places a new order using the default production strategy ({@link StockDeductionStrategy#ATOMIC_CONDITIONAL_UPDATE}).
     */
    OrderResponse placeOrder(PlaceOrderRequest request, Long customerId, String customerName);

    /**
     * Places a new order using the default strategy while persisting a caller-supplied DB-level {@code idempotencyKey}.
     */
    default OrderResponse placeOrderWithIdempotencyKey(
            PlaceOrderRequest request,
            Long customerId,
            String customerName,
            String idempotencyKey) {
        return placeOrder(request, customerId, customerName);
    }

    /**
     * Places a new order using an explicit concurrency control strategy for comparison and verification.
     */
    OrderResponse placeOrder(
            PlaceOrderRequest request,
            Long customerId,
            String customerName,
            StockDeductionStrategy strategy);

    /**
     * Advances an order along its valid backoffice state transition graph ({@code PENDING -> CONFIRMED -> PAID -> SHIPPING -> COMPLETED}).
     */
    OrderResponse updateOrderStatus(
            Long orderId,
            UpdateOrderStatusRequest request,
            String actorUsername,
            String actorRole);

    /**
     * Cancels an eligible order and atomically restores product inventory under a pessimistic order row lock.
     */
    OrderResponse cancelOrder(
            Long orderId,
            CancelOrderRequest request,
            Long actorUserId,
            String actorUsername,
            String actorRole,
            boolean privilegedActor);
}
