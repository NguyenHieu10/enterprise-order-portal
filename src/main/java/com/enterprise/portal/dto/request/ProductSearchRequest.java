package com.enterprise.portal.dto.request;

import com.enterprise.portal.dto.request.validation.PriceRangeAware;
import com.enterprise.portal.dto.request.validation.ValidPriceRange;
import com.enterprise.portal.entity.mysql.ProductStatus;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

/**
 * Query parameters for filtering, sorting, and paginating catalog products.
 */
@ValidPriceRange
public record ProductSearchRequest(
        @Size(max = 50, message = "Category must not exceed 50 characters")
        String category,

        ProductStatus status,

        @DecimalMin(value = "0.00", message = "minPrice must be non-negative")
        BigDecimal minPrice,

        @DecimalMin(value = "0.00", message = "maxPrice must be non-negative")
        BigDecimal maxPrice,

        @Size(max = 100, message = "Keyword must not exceed 100 characters")
        String keyword,

        @Min(value = 0, message = "page must be >= 0")
        Integer page,

        @Min(value = 1, message = "size must be >= 1")
        @Max(value = 100, message = "size must be <= 100")
        Integer size,

        String sortBy,

        String sortDir)
        implements PriceRangeAware {

    public static final int DEFAULT_PAGE = 0;
    public static final int DEFAULT_SIZE = 20;
    public static final String DEFAULT_SORT_BY = "createdAt";
    public static final String DEFAULT_SORT_DIR = "desc";

    public int resolvedPage() {
        return page != null ? page : DEFAULT_PAGE;
    }

    public int resolvedSize() {
        return size != null ? size : DEFAULT_SIZE;
    }
}
