package com.enterprise.portal.dto.request;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * Request payload for placing a new customer order.
 */
public record PlaceOrderRequest(
        @NotEmpty(message = "Order must contain at least one item")
        @Size(max = 50, message = "Order must not exceed 50 line items")
        @Valid
        List<OrderItemRequest> items) {
}
