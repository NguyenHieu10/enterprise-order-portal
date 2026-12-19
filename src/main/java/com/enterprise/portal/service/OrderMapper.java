package com.enterprise.portal.service;

import com.enterprise.portal.dto.response.OrderItemResponse;
import com.enterprise.portal.dto.response.OrderResponse;
import com.enterprise.portal.entity.mysql.Order;
import com.enterprise.portal.entity.mysql.OrderItem;
import java.util.Comparator;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Maps initialized {@link Order} aggregates and {@link OrderItem} children to immutable REST DTOs.
 */
@Component
public class OrderMapper {

    private static final Comparator<OrderItem> ITEM_ORDER =
            Comparator.comparing(OrderItem::getId, Comparator.nullsLast(Long::compareTo));

    public OrderResponse toResponse(Order order) {
        if (order == null) {
            throw new IllegalArgumentException("order must not be null");
        }
        List<OrderItem> rawItems = order.getOrderItems();
        List<OrderItemResponse> itemResponses = (rawItems == null || rawItems.isEmpty())
                ? List.of()
                : rawItems.stream()
                        .sorted(ITEM_ORDER)
                        .map(this::toItemResponse)
                        .toList();

        return new OrderResponse(
                order.getId(),
                order.getOrderCode(),
                order.getCustomerId(),
                order.getCustomerName(),
                order.getStatus(),
                order.getTotalAmount(),
                order.getCreatedAt(),
                order.getUpdatedAt(),
                itemResponses);
    }

    public OrderItemResponse toItemResponse(OrderItem item) {
        if (item == null) {
            throw new IllegalArgumentException("item must not be null");
        }
        return new OrderItemResponse(
                item.getId(),
                item.getProductId(),
                item.getProductNameSnapshot(),
                item.getUnitPrice(),
                item.getQuantity(),
                item.getSubtotal());
    }
}
