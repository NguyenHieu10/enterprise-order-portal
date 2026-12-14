package com.enterprise.portal.event;

/**
 * Port for delivering customer or staff notifications after order creation.
 */
@FunctionalInterface
public interface OrderNotificationSender {

    void sendOrderConfirmation(OrderCreatedEvent event);
}
