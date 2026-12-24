package com.enterprise.portal.event;

import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.repository.mongo.OrderAuditLogRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * MongoDB implementation of {@link OrderAuditWriter} that replaces the fallback logging bean
 * via {@code @ConditionalOnMissingBean} and persists post-commit order lifecycle events asynchronously.
 */
@Component
@RequiredArgsConstructor
public class MongoOrderAuditWriter implements OrderAuditWriter {

    public static final String ACTION_CREATED = "CREATED";
    public static final String ACTION_STATUS_CHANGED = "STATUS_CHANGED";
    public static final String ACTION_CANCELLED = "CANCELLED";

    private final OrderAuditLogRepository orderAuditLogRepository;

    @Override
    public void writeAudit(OrderCreatedEvent event) {
        if (event == null) {
            throw new IllegalArgumentException("event must not be null");
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (event.customerId() != null) {
            metadata.put("customerId", event.customerId());
        }
        if (event.customerName() != null) {
            metadata.put("customerName", event.customerName());
        }
        if (event.totalAmount() != null) {
            // Lưu BigDecimal dạng chuỗi thập phân chuẩn để tránh mất độ chính xác dấu phẩy động trên BSON
            metadata.put("totalAmount", event.totalAmount().toPlainString());
        }

        OrderAuditLog auditLog = OrderAuditLog.builder()
                .orderId(event.orderId())
                .orderCode(event.orderCode())
                .action(ACTION_CREATED)
                .previousStatus(null)
                .newStatus(OrderStatus.PENDING.name())
                .actorUsername(event.actorUsername())
                .actorRole(event.actorRole())
                .clientIp(event.clientIp())
                .traceId(event.traceId())
                .metadata(metadata)
                .createdAt(event.occurredAt() != null ? event.occurredAt() : Instant.now())
                .build();

        orderAuditLogRepository.save(auditLog);
    }

    @Override
    public void writeStatusChangeAudit(OrderStatusChangedEvent event) {
        if (event == null) {
            throw new IllegalArgumentException("event must not be null");
        }
        String action = event.newStatus() == OrderStatus.CANCELLED
                ? ACTION_CANCELLED
                : ACTION_STATUS_CHANGED;

        Map<String, Object> metadata = new LinkedHashMap<>();
        if (event.reason() != null && !event.reason().isBlank()) {
            metadata.put("reason", event.reason().strip());
        }

        OrderAuditLog auditLog = OrderAuditLog.builder()
                .orderId(event.orderId())
                .orderCode(event.orderCode())
                .action(action)
                .previousStatus(event.previousStatus() != null ? event.previousStatus().name() : null)
                .newStatus(event.newStatus() != null ? event.newStatus().name() : null)
                .actorUsername(event.actorUsername())
                .actorRole(event.actorRole())
                .traceId(event.traceId())
                .metadata(metadata)
                .createdAt(event.occurredAt() != null ? event.occurredAt() : Instant.now())
                .build();

        orderAuditLogRepository.save(auditLog);
    }
}
