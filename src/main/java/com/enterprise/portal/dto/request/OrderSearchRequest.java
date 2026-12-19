package com.enterprise.portal.dto.request;

import com.enterprise.portal.entity.mysql.OrderStatus;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.LocalDateTime;
import org.springframework.format.annotation.DateTimeFormat;

/**
 * Query parameters for filtering, sorting, and paginating customer orders.
 */
public record OrderSearchRequest(
        @Min(value = 1, message = "customerId must be positive")
        Long customerId,

        OrderStatus status,

        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
        LocalDateTime fromDate,

        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
        LocalDateTime toDate,

        @Min(value = 0, message = "page must be >= 0")
        Integer page,

        @Min(value = 1, message = "size must be >= 1")
        @Max(value = 100, message = "size must be <= 100")
        Integer size,

        String sortBy,

        String sortDir) {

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
