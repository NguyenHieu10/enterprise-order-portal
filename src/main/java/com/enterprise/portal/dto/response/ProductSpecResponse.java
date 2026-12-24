package com.enterprise.portal.dto.response;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Response view of dynamic category-specific product attributes stored in MongoDB.
 */
public record ProductSpecResponse(
        String id,
        Long productId,
        String sku,
        String category,
        Map<String, Object> attributes,
        List<String> tags,
        Instant updatedAt) {

    public ProductSpecResponse {
        // Dùng LinkedHashMap bọc unmodifiableMap thay vì Map.copyOf để phòng thủ an toàn nếu thuộc tính Mongo có value null
        attributes = attributes == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
        tags = tags == null ? List.of() : List.copyOf(tags);
    }
}
