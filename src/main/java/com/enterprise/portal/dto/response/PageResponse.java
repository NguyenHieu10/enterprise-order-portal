package com.enterprise.portal.dto.response;

import java.util.List;
import org.springframework.data.domain.Page;

/**
 * Standard pagination metadata wrapper returned inside {@link ApiResponse}.
 */
public record PageResponse<T>(
        List<T> items,
        int page,
        int size,
        long totalElements,
        int totalPages,
        boolean hasNext,
        boolean hasPrevious) {

    public static <T> PageResponse<T> from(Page<T> springPage) {
        if (springPage == null) {
            throw new IllegalArgumentException("springPage must not be null");
        }
        return new PageResponse<>(
                List.copyOf(springPage.getContent()),
                springPage.getNumber(),
                springPage.getSize(),
                springPage.getTotalElements(),
                springPage.getTotalPages(),
                springPage.hasNext(),
                springPage.hasPrevious());
    }
}
