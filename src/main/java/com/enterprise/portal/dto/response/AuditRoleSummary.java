package com.enterprise.portal.dto.response;

/**
 * Aggregated audit log count grouped by actor role.
 */
public record AuditRoleSummary(
        String actorRole,
        long count) {
}
