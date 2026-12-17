package com.enterprise.portal.dto.request;

import jakarta.validation.constraints.NotNull;

/**
 * Input payload for atomically incrementing or decrementing product stock.
 */
public record AdjustStockRequest(
        @NotNull(message = "Stock delta is required")
        Integer delta) {
}
