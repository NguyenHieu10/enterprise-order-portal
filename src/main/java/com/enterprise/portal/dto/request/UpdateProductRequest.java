package com.enterprise.portal.dto.request;

import com.enterprise.portal.entity.mysql.ProductStatus;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

/**
 * Input payload for updating product catalog metadata without modifying inventory stock.
 */
public record UpdateProductRequest(
        @NotBlank(message = "Product name must not be blank")
        @Size(max = 150, message = "Product name must not exceed 150 characters")
        String name,

        @NotBlank(message = "Category must not be blank")
        @Size(max = 50, message = "Category must not exceed 50 characters")
        String category,

        @NotNull(message = "Price is required")
        @DecimalMin(value = "0.00", message = "Price must be non-negative")
        @Digits(integer = 13, fraction = 2, message = "Price must have at most 13 integer digits and 2 decimals")
        BigDecimal price,

        @NotNull(message = "Status is required")
        ProductStatus status) {
}
