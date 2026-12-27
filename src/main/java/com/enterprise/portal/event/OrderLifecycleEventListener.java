package com.enterprise.portal.event;

import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.observability.PortalBusinessMetrics;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Listens for order domain events strictly after the originating MySQL transaction commits,
 * keeping HikariCP connections decoupled from asynchronous audit, notification, and metric work.
 */
@Component
@RequiredArgsConstructor
public class OrderLifecycleEventListener {

    private final OrderPostProcessDispatcher postProcessDispatcher;
    private final PortalBusinessMetrics businessMetrics;

    // Chỉ đẩy tác vụ hậu xử lý sau khi MySQL commit để tránh sinh audit/email/metric ma nếu transaction rollback
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderCreated(OrderCreatedEvent event) {
        businessMetrics.recordOrderPlaced();
        postProcessDispatcher.dispatchOrderCreated(event);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderStatusChanged(OrderStatusChangedEvent event) {
        if (event != null && event.newStatus() == OrderStatus.CANCELLED) {
            businessMetrics.recordOrderCancelled();
        }
        postProcessDispatcher.dispatchOrderStatusChanged(event);
    }
}
