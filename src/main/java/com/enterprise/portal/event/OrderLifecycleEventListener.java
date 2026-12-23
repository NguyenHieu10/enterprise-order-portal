package com.enterprise.portal.event;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Listens for order domain events strictly after the originating MySQL transaction commits,
 * keeping HikariCP connections decoupled from asynchronous audit and notification work.
 */
@Component
@RequiredArgsConstructor
public class OrderLifecycleEventListener {

    private final OrderPostProcessDispatcher postProcessDispatcher;

    // Chỉ đẩy tác vụ hậu xử lý sau khi MySQL commit để tránh sinh audit/email ma nếu transaction rollback
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderCreated(OrderCreatedEvent event) {
        postProcessDispatcher.dispatchOrderCreated(event);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderStatusChanged(OrderStatusChangedEvent event) {
        postProcessDispatcher.dispatchOrderStatusChanged(event);
    }
}
