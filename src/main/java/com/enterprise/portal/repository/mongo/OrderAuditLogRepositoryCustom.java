package com.enterprise.portal.repository.mongo;

import com.enterprise.portal.dto.response.AuditActionSummary;
import com.enterprise.portal.dto.response.AuditRoleSummary;
import java.time.Instant;
import java.util.List;

/**
 * Custom MongoDB Aggregation Pipeline queries for order audit analytics.
 */
public interface OrderAuditLogRepositoryCustom {

    /**
     * Aggregates audit log counts and latest timestamps grouped by {@code action}.
     */
    List<AuditActionSummary> summarizeByAction(Instant from, Instant to);

    /**
     * Aggregates audit log counts grouped by {@code actorRole}.
     */
    List<AuditRoleSummary> summarizeByActorRole(Instant from, Instant to);
}
