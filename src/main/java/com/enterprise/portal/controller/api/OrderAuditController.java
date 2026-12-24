package com.enterprise.portal.controller.api;

import com.enterprise.portal.aop.LogExecutionTime;
import com.enterprise.portal.dto.response.ApiResponse;
import com.enterprise.portal.dto.response.OrderAuditLogResponse;
import com.enterprise.portal.dto.response.OrderAuditSummaryResponse;
import com.enterprise.portal.service.OrderAuditService;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints exposing MongoDB-backed order audit history and aggregation analytics for backoffice staff.
 */
@RestController
@RequestMapping("/api/v1/orders")
@RequiredArgsConstructor
public class OrderAuditController {

    private final OrderAuditService orderAuditService;

    @GetMapping("/{id}/audit-logs")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    @LogExecutionTime(warnThresholdMs = 300, operation = "orders.auditLogs")
    public ApiResponse<List<OrderAuditLogResponse>> getOrderAuditLogs(@PathVariable Long id) {
        return ApiResponse.ok(orderAuditService.getAuditTrailByOrderId(id));
    }

    @GetMapping("/audit-logs/summary")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    @LogExecutionTime(warnThresholdMs = 500, operation = "orders.auditSummary")
    public ApiResponse<OrderAuditSummaryResponse> getOrderAuditSummary(
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to) {
        return ApiResponse.ok(orderAuditService.summarizeAuditLogs(from, to));
    }
}
