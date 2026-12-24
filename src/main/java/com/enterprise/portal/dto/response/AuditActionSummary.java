package com.enterprise.portal.dto.response;

import java.time.Instant;

/**
 * Aggregated audit log count and latest occurrence timestamp grouped by order action.
 */
public record AuditActionSummary(
        String action,
        long count,
        Instant latestOccurredAt) {
}
