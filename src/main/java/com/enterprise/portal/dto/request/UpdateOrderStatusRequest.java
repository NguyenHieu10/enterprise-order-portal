package com.enterprise.portal.dto.request;

import com.enterprise.portal.entity.mysql.OrderStatus;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Request payload for advancing an order through its allowed backoffice lifecycle transitions.
 */
public record UpdateOrderStatusRequest(
        @NotNull(message = "Target order status is required")
        OrderStatus targetStatus,

        @Size(max = 255, message = "Reason must not exceed 255 characters")
        String reason) {
}
