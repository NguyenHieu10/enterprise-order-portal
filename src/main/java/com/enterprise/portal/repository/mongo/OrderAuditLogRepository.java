package com.enterprise.portal.repository.mongo;

import com.enterprise.portal.entity.mongo.OrderAuditLog;
import java.util.List;
import org.springframework.data.mongodb.repository.MongoRepository;

/**
 * Spring Data MongoDB repository for {@code order_audit_logs}.
 */
public interface OrderAuditLogRepository
        extends MongoRepository<OrderAuditLog, String>, OrderAuditLogRepositoryCustom {

    // Tận dụng Compound Index { orderId: 1, createdAt: -1 } để đọc lịch sử đơn hàng không cần sort trên RAM
    List<OrderAuditLog> findByOrderIdOrderByCreatedAtDesc(Long orderId);

    List<OrderAuditLog> findByOrderCodeOrderByCreatedAtDesc(String orderCode);
}
