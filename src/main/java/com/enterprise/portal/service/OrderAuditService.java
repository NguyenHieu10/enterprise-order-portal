package com.enterprise.portal.service;

import com.enterprise.portal.dto.response.OrderAuditLogResponse;
import com.enterprise.portal.dto.response.OrderAuditSummaryResponse;
import java.time.Instant;
import java.util.List;

/**
 * Query and analytics service backed by MongoDB {@code order_audit_logs}.
 */
public interface OrderAuditService {

    List<OrderAuditLogResponse> getAuditTrailByOrderId(Long orderId);

    OrderAuditSummaryResponse summarizeAuditLogs(Instant from, Instant to);
}
