package com.enterprise.portal.event;

import com.enterprise.portal.config.AsyncConfig;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * Dispatches independent post-order tasks (audit logging and notifications) onto the bounded async pool.
 */
@Service
public class OrderPostProcessDispatcher {

    private static final Logger log = LoggerFactory.getLogger(OrderPostProcessDispatcher.class);

    private final ExecutorService orderAsyncExecutor;
    private final OrderAuditWriter auditWriter;
    private final OrderNotificationSender notificationSender;

    public OrderPostProcessDispatcher(
            @Qualifier(AsyncConfig.ORDER_ASYNC_EXECUTOR) ExecutorService orderAsyncExecutor,
            OrderAuditWriter auditWriter,
            OrderNotificationSender notificationSender) {
        this.orderAsyncExecutor = orderAsyncExecutor;
        this.auditWriter = auditWriter;
        this.notificationSender = notificationSender;
    }

    /**
     * Submits audit writing and customer notification as isolated asynchronous tasks.
     */
    public void dispatchOrderCreated(OrderCreatedEvent event) {
        if (event == null) {
            throw new IllegalArgumentException("event must not be null");
        }
        submitSafely("audit", event.orderId(), event.orderCode(), event.traceId(), () -> auditWriter.writeAudit(event));
        submitSafely(
                "notification",
                event.orderId(),
                event.orderCode(),
                event.traceId(),
                () -> notificationSender.sendOrderConfirmation(event));
    }

    /**
     * Submits status-transition audit writing onto the bounded async pool after transaction commit.
     */
    public void dispatchOrderStatusChanged(OrderStatusChangedEvent event) {
        if (event == null) {
            throw new IllegalArgumentException("event must not be null");
        }
        submitSafely(
                "status-audit",
                event.orderId(),
                event.orderCode(),
                event.traceId(),
                () -> auditWriter.writeStatusChangeAudit(event));
    }

    private void submitSafely(String taskName, Long orderId, String orderCode, String traceId, Runnable action) {
        // Dùng execute() thay vì submit() kết hợp try/catch để không bị nuốt exception trong Future
        Runnable safeTask = AsyncConfig.wrapWithMdc(() -> {
            try {
                action.run();
            } catch (RuntimeException ex) {
                log.error("Post-order async task failed: task={}, orderId={}, orderCode={}, traceId={}",
                        taskName, orderId, orderCode, traceId, ex);
            }
        });

        try {
            orderAsyncExecutor.execute(safeTask);
        } catch (RejectedExecutionException ex) {
            log.error("Post-order async task rejected: task={}, orderId={}, orderCode={}, traceId={}",
                    taskName, orderId, orderCode, traceId, ex);
        }
    }
}
