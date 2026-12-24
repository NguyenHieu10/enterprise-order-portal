package com.enterprise.portal.dto.response;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Response view of a single order lifecycle audit record stored in MongoDB.
 */
public record OrderAuditLogResponse(
        String id,
        Long orderId,
        String orderCode,
        String action,
        String previousStatus,
        String newStatus,
        String actorUsername,
        String actorRole,
        String clientIp,
        String traceId,
        Map<String, Object> metadata,
        Instant createdAt) {

    public OrderAuditLogResponse {
        metadata = metadata == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }
}
