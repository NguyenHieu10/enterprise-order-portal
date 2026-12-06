package com.enterprise.portal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.enterprise.portal.entity.mysql.Order;
import com.enterprise.portal.entity.mysql.OrderItem;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.util.RedisKeys;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests covering order state transitions, domain entity behavior, and Redis key formatting.
 */
class DataFoundationUnitTest {

    @Test
    @DisplayName("OrderStatus validates full transition matrix including terminal states and null target")
    void shouldValidateOrderStatusTransitions() {
        assertTrue(OrderStatus.PENDING.canTransitionTo(OrderStatus.CONFIRMED));
        assertTrue(OrderStatus.PENDING.canTransitionTo(OrderStatus.CANCELLED));
        assertFalse(OrderStatus.PENDING.canTransitionTo(OrderStatus.PENDING));
        assertFalse(OrderStatus.PENDING.canTransitionTo(OrderStatus.PAID));
        assertFalse(OrderStatus.PENDING.canTransitionTo(OrderStatus.SHIPPING));
        assertFalse(OrderStatus.PENDING.canTransitionTo(OrderStatus.COMPLETED));
        assertFalse(OrderStatus.PENDING.canTransitionTo(null));

        assertTrue(OrderStatus.CONFIRMED.canTransitionTo(OrderStatus.PAID));
        assertTrue(OrderStatus.CONFIRMED.canTransitionTo(OrderStatus.CANCELLED));
        assertFalse(OrderStatus.CONFIRMED.canTransitionTo(OrderStatus.PENDING));
        assertFalse(OrderStatus.CONFIRMED.canTransitionTo(OrderStatus.CONFIRMED));
        assertFalse(OrderStatus.CONFIRMED.canTransitionTo(OrderStatus.SHIPPING));
        assertFalse(OrderStatus.CONFIRMED.canTransitionTo(OrderStatus.COMPLETED));
        assertFalse(OrderStatus.CONFIRMED.canTransitionTo(null));

        assertTrue(OrderStatus.PAID.canTransitionTo(OrderStatus.SHIPPING));
        assertTrue(OrderStatus.PAID.canTransitionTo(OrderStatus.CANCELLED));
        assertFalse(OrderStatus.PAID.canTransitionTo(OrderStatus.PENDING));
        assertFalse(OrderStatus.PAID.canTransitionTo(OrderStatus.CONFIRMED));
        assertFalse(OrderStatus.PAID.canTransitionTo(OrderStatus.PAID));
        assertFalse(OrderStatus.PAID.canTransitionTo(OrderStatus.COMPLETED));
        assertFalse(OrderStatus.PAID.canTransitionTo(null));

        assertTrue(OrderStatus.SHIPPING.canTransitionTo(OrderStatus.COMPLETED));
        assertFalse(OrderStatus.SHIPPING.canTransitionTo(OrderStatus.PENDING));
        assertFalse(OrderStatus.SHIPPING.canTransitionTo(OrderStatus.CONFIRMED));
        assertFalse(OrderStatus.SHIPPING.canTransitionTo(OrderStatus.PAID));
        assertFalse(OrderStatus.SHIPPING.canTransitionTo(OrderStatus.SHIPPING));
        assertFalse(OrderStatus.SHIPPING.canTransitionTo(OrderStatus.CANCELLED));
        assertFalse(OrderStatus.SHIPPING.canTransitionTo(null));

        for (OrderStatus target : OrderStatus.values()) {
            assertFalse(OrderStatus.COMPLETED.canTransitionTo(target));
            assertFalse(OrderStatus.CANCELLED.canTransitionTo(target));
        }
        assertFalse(OrderStatus.COMPLETED.canTransitionTo(null));
        assertFalse(OrderStatus.CANCELLED.canTransitionTo(null));
    }

    @Test
    @DisplayName("Order & OrderItem sync bidirectional relation and recalculate BigDecimal totals accurately")
    void shouldSyncBidirectionalOrderItemsAndRecalculateTotal() {
        Order order = Order.builder()
                .orderCode("ORD-20261206-000001")
                .customerId(1L)
                .customerName("Nguyen Van A")
                .build();

        OrderItem laptop = OrderItem.builder()
                .productId(1L)
                .productNameSnapshot("ThinkPad X1 Carbon")
                .unitPrice(new BigDecimal("150000.50"))
                .quantity(2)
                .build();

        OrderItem mouse = OrderItem.builder()
                .productId(2L)
                .productNameSnapshot("Wireless Mouse")
                .unitPrice(new BigDecimal("29999.90"))
                .quantity(1)
                .build();

        OrderItem freeGift = OrderItem.builder()
                .productId(3L)
                .productNameSnapshot("Laptop Sleeve Promo")
                .unitPrice(BigDecimal.ZERO)
                .quantity(1)
                .build();

        BigDecimal laptopSubtotal = laptop.calculateSubtotal();
        BigDecimal mouseSubtotal = mouse.calculateSubtotal();
        BigDecimal freeGiftSubtotal = freeGift.calculateSubtotal();
        assertEquals(0, new BigDecimal("300001.00").compareTo(laptopSubtotal));
        assertEquals(0, new BigDecimal("29999.90").compareTo(mouseSubtotal));
        assertEquals(0, BigDecimal.ZERO.compareTo(freeGiftSubtotal));

        order.addItem(laptop);
        order.addItem(mouse);
        order.addItem(freeGift);
        BigDecimal totalAfterAdd = order.recalculateTotalAmount();

        assertEquals(3, order.getOrderItems().size());
        assertSame(order, laptop.getOrder());
        assertSame(order, mouse.getOrder());
        assertSame(order, freeGift.getOrder());
        assertEquals(0, new BigDecimal("330000.90").compareTo(totalAfterAdd));
        assertEquals(0, new BigDecimal("330000.90").compareTo(order.getTotalAmount()));

        order.removeItem(laptop);
        BigDecimal totalAfterRemove = order.recalculateTotalAmount();

        assertEquals(2, order.getOrderItems().size());
        assertNull(laptop.getOrder());
        assertSame(order, mouse.getOrder());
        assertEquals(0, new BigDecimal("29999.90").compareTo(totalAfterRemove));
        assertEquals(0, new BigDecimal("29999.90").compareTo(order.getTotalAmount()));

        OrderItem negativePriceItem = OrderItem.builder()
                .unitPrice(new BigDecimal("-1.00"))
                .quantity(1)
                .build();
        OrderItem zeroQuantityItem = OrderItem.builder()
                .unitPrice(new BigDecimal("100.00"))
                .quantity(0)
                .build();
        OrderItem nullPriceItem = OrderItem.builder()
                .quantity(1)
                .build();
        OrderItem roundedItem = OrderItem.builder()
                .unitPrice(new BigDecimal("10.005"))
                .quantity(1)
                .build();
        assertThrows(IllegalArgumentException.class, negativePriceItem::calculateSubtotal);
        assertThrows(IllegalArgumentException.class, zeroQuantityItem::calculateSubtotal);
        assertThrows(IllegalArgumentException.class, nullPriceItem::calculateSubtotal);
        assertThrows(NullPointerException.class, () -> order.addItem(null));
        assertEquals(new BigDecimal("10.01"), roundedItem.calculateSubtotal());
    }

    @Test
    @DisplayName("JPA entities keep equals/hashCode stable across Transient -> Persisted states")
    void shouldMaintainEntityEqualityAndHashSetStability() {
        assertNotEquals(new Product(), new Product());
        assertNotEquals(new Order(), new Order());
        assertNotEquals(new OrderItem(), new OrderItem());

        Order order = Order.builder().orderCode("ORD-20261206-000002").build();
        Set<Order> orders = new HashSet<>();
        orders.add(order);
        order.setId(42L);
        assertTrue(orders.contains(order));

        Order samePersistedOrder = Order.builder().id(42L).build();
        assertEquals(order, samePersistedOrder);
        assertEquals(order.hashCode(), samePersistedOrder.hashCode());
    }

    @Test
    @DisplayName("RedisKeys builds all 6 patterns, exposes expected TTLs, and rejects invalid inputs")
    void shouldBuildValidRedisKeysAndRejectInvalidInputs() {
        assertEquals(Duration.ofMinutes(10), RedisKeys.PRODUCT_CACHE_TTL);
        assertEquals(Duration.ofSeconds(60), RedisKeys.PRODUCT_NULL_CACHE_TTL);
        assertEquals(Duration.ofHours(24), RedisKeys.ORDER_IDEMPOTENCY_TTL);
        assertEquals(Duration.ofDays(7), RedisKeys.AUTH_REFRESH_TOKEN_TTL);
        assertEquals(Duration.ofSeconds(60), RedisKeys.DEFAULT_RATE_LIMIT_WINDOW);

        assertEquals("portal:cache:product:10", RedisKeys.productCacheKey(10L));
        assertEquals("portal:cache:product:null:10", RedisKeys.productNullCacheKey(10L));
        assertEquals("portal:order:idempotency:req-123", RedisKeys.orderIdempotencyKey("  req-123  "));
        assertEquals("portal:auth:blacklist:jti-abc", RedisKeys.authBlacklistKey(" jti-abc "));
        assertEquals("portal:auth:refresh:5:tok-1", RedisKeys.authRefreshTokenKey(5L, " tok-1 "));
        assertEquals("portal:ratelimit:orders:127.0.0.1", RedisKeys.rateLimitKey(" orders ", " 127.0.0.1 "));

        assertThrows(IllegalArgumentException.class, () -> RedisKeys.productCacheKey(null));
        assertThrows(IllegalArgumentException.class, () -> RedisKeys.productCacheKey(0L));
        assertThrows(IllegalArgumentException.class, () -> RedisKeys.productNullCacheKey(-1L));
        assertThrows(IllegalArgumentException.class, () -> RedisKeys.orderIdempotencyKey(null));
        assertThrows(IllegalArgumentException.class, () -> RedisKeys.orderIdempotencyKey("   "));
        assertThrows(IllegalArgumentException.class, () -> RedisKeys.orderIdempotencyKey("req 123"));
        assertThrows(IllegalArgumentException.class, () -> RedisKeys.authBlacklistKey(""));
        assertThrows(IllegalArgumentException.class, () -> RedisKeys.authBlacklistKey("jti\tabc"));
        assertThrows(IllegalArgumentException.class, () -> RedisKeys.authRefreshTokenKey(0L, "tok-1"));
        assertThrows(IllegalArgumentException.class, () -> RedisKeys.authRefreshTokenKey(5L, "   "));
        assertThrows(IllegalArgumentException.class, () -> RedisKeys.rateLimitKey("   ", "127.0.0.1"));
        assertThrows(IllegalArgumentException.class, () -> RedisKeys.rateLimitKey("orders", null));
    }
}
