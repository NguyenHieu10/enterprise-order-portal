package com.enterprise.portal.service.impl;

import com.enterprise.portal.dto.response.AuditActionSummary;
import com.enterprise.portal.dto.response.AuditRoleSummary;
import com.enterprise.portal.dto.response.OrderAuditLogResponse;
import com.enterprise.portal.dto.response.OrderAuditSummaryResponse;
import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mongo.OrderAuditLogRepository;
import com.enterprise.portal.repository.mysql.OrderRepository;
import com.enterprise.portal.service.OrderAuditService;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Service reading order audit trails and running MongoDB Aggregation analytics over {@code order_audit_logs}.
 */
@Service
@RequiredArgsConstructor
public class OrderAuditServiceImpl implements OrderAuditService {

    private final OrderRepository orderRepository;
    private final OrderAuditLogRepository orderAuditLogRepository;

    @Override
    public List<OrderAuditLogResponse> getAuditTrailByOrderId(Long orderId) {
        if (orderId == null || orderId <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Order ID must be positive");
        }
        // Xác minh đơn hàng tồn tại trên MySQL để phân biệt rõ 404 với đơn hợp lệ nhưng chưa có log
        if (!orderRepository.existsById(orderId)) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND, "Order not found: " + orderId);
        }

        return orderAuditLogRepository.findByOrderIdOrderByCreatedAtDesc(orderId).stream()
                .map(OrderAuditServiceImpl::toResponse)
                .toList();
    }

    @Override
    public OrderAuditSummaryResponse summarizeAuditLogs(Instant from, Instant to) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new BusinessException(
                    ErrorCode.VALIDATION_ERROR,
                    "from timestamp must not be after to timestamp");
        }

        List<AuditActionSummary> byAction = orderAuditLogRepository.summarizeByAction(from, to);
        List<AuditRoleSummary> byActorRole = orderAuditLogRepository.summarizeByActorRole(from, to);
        long totalEvents = byAction.stream()
                .mapToLong(AuditActionSummary::count)
                .sum();

        return new OrderAuditSummaryResponse(totalEvents, byAction, byActorRole);
    }

    private static OrderAuditLogResponse toResponse(OrderAuditLog log) {
        return new OrderAuditLogResponse(
                log.getId(),
                log.getOrderId(),
                log.getOrderCode(),
                log.getAction(),
                log.getPreviousStatus(),
                log.getNewStatus(),
                log.getActorUsername(),
                log.getActorRole(),
                log.getClientIp(),
                log.getTraceId(),
                log.getMetadata(),
                log.getCreatedAt());
    }
}
