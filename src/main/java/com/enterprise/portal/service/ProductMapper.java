package com.enterprise.portal.service;

import com.enterprise.portal.dto.request.CreateProductRequest;
import com.enterprise.portal.dto.request.UpdateProductRequest;
import com.enterprise.portal.dto.response.ProductResponse;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * Maps between {@link Product} entities and REST request/response DTOs.
 */
@Component
public class ProductMapper {

    public Product toEntity(CreateProductRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }
        int initialStock = request.stock();
        ProductStatus initialStatus = initialStock == 0 ? ProductStatus.OUT_OF_STOCK : ProductStatus.ACTIVE;
        return Product.builder()
                .sku(request.sku().strip())
                .name(request.name().strip())
                // Chuẩn hóa category in hoa theo Locale.ROOT để khớp chính xác Composite Index
                .category(request.category().strip().toUpperCase(Locale.ROOT))
                .price(normalizePrice(request.price()))
                .stock(initialStock)
                .status(initialStatus)
                .build();
    }

    public void applyUpdate(Product product, UpdateProductRequest request) {
        if (product == null) {
            throw new IllegalArgumentException("product must not be null");
        }
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }
        // Cố ý không cập nhật sku và stock tại đây; tồn kho đi qua PATCH /{id}/stock nguyên tử riêng
        product.setName(request.name().strip());
        product.setCategory(request.category().strip().toUpperCase(Locale.ROOT));
        product.setPrice(normalizePrice(request.price()));
        product.setStatus(request.status());
    }

    public ProductResponse toResponse(Product product) {
        if (product == null) {
            throw new IllegalArgumentException("product must not be null");
        }
        return new ProductResponse(
                product.getId(),
                product.getSku(),
                product.getName(),
                product.getCategory(),
                product.getPrice(),
                product.getStock(),
                product.getStatus(),
                product.getCreatedAt(),
                product.getUpdatedAt());
    }

    private static BigDecimal normalizePrice(BigDecimal price) {
        return price.setScale(2, RoundingMode.HALF_UP);
    }
}
