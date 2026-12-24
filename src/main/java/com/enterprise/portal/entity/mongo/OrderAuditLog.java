package com.enterprise.portal.entity.mongo;

import java.time.Instant;
import java.util.Map;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

/**
 * Audit trail document stored in MongoDB collection {@code order_audit_logs}.
 */
@Document(collection = "order_audit_logs")
@CompoundIndex(name = "idx_order_audit_order_created", def = "{'orderId': 1, 'createdAt': -1}")
@CompoundIndex(name = "idx_order_audit_created_action", def = "{'createdAt': -1, 'action': 1}")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class OrderAuditLog {

    @Id
    private String id;

    @Indexed
    private Long orderId;

    @Indexed
    private String orderCode;

    private String action;

    private String previousStatus;

    private String newStatus;

    private String actorUsername;

    private String actorRole;

    private String clientIp;

    private String traceId;

    private Map<String, Object> metadata;

    private Instant createdAt;
}
