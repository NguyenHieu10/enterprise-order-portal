package com.enterprise.portal.dto.response;

import java.util.List;

/**
 * Summary response produced by MongoDB Aggregation Pipelines over {@code order_audit_logs}.
 */
public record OrderAuditSummaryResponse(
        long totalEvents,
        List<AuditActionSummary> byAction,
        List<AuditRoleSummary> byActorRole) {

    public OrderAuditSummaryResponse {
        byAction = byAction == null ? List.of() : List.copyOf(byAction);
        byActorRole = byActorRole == null ? List.of() : List.copyOf(byActorRole);
    }
}
