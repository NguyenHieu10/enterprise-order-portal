package com.enterprise.portal.dto.request;

import com.enterprise.portal.dto.request.validation.ValidSku;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

/**
 * Input payload for creating a new product.
 */
public record CreateProductRequest(
        @NotBlank(message = "SKU must not be blank")
        @ValidSku
        String sku,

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

        @NotNull(message = "Initial stock is required")
        @Min(value = 0, message = "Initial stock must be non-negative")
        Integer stock) {
}
