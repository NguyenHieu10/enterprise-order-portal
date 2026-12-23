package com.enterprise.portal.dto.request;

import jakarta.validation.constraints.Size;

/**
 * Optional request payload carrying the cancellation reason when cancelling an order.
 */
public record CancelOrderRequest(
        @Size(max = 255, message = "Reason must not exceed 255 characters")
        String reason) {
}
