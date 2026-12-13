package com.enterprise.portal.service.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.enterprise.portal.entity.mysql.Order;
import com.enterprise.portal.entity.mysql.OrderItem;
import com.enterprise.portal.entity.mysql.OrderStatus;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link OrderStatisticsService}.
 */
class OrderStatisticsServiceTest {
    private final OrderStatisticsService service = new OrderStatisticsService();

    @Test
    @DisplayName("Calculates revenue and order counts grouped by status with exact BigDecimal precision")
    void shouldCalculateRevenueAndCountByStatus() {
        List<Order> orders = List.of(
            Order.builder().status(OrderStatus.PAID).totalAmount(new BigDecimal("0.10")).build(),
            Order.builder().status(OrderStatus.PAID).totalAmount(new BigDecimal("0.20")).build(),
            Order.builder().status(OrderStatus.PENDING).totalAmount(null).build(),
            Order.builder().status(OrderStatus.CANCELLED).totalAmount(new BigDecimal("500.00")).build(),
            Order.builder().status(null).totalAmount(new BigDecimal("100.00")).build()
        );
        Map<OrderStatus, BigDecimal> revenue = service.calculateRevenueByStatus(orders);
        Map<OrderStatus, Long> counts = service.countOrdersByStatus(orders);

        assertEquals(2L, counts.get(OrderStatus.PAID));
        assertEquals(1L, counts.get(OrderStatus.PENDING));
        assertEquals(1L, counts.get(OrderStatus.CANCELLED));
        assertEquals(3, counts.size());

        assertEquals(0, new BigDecimal("0.30").compareTo(revenue.get(OrderStatus.PAID)));
        assertEquals(0, BigDecimal.ZERO.compareTo(revenue.get(OrderStatus.PENDING)));
        assertEquals(0, new BigDecimal("500.00").compareTo(revenue.get(OrderStatus.CANCELLED)));
    }

    @Test
    @DisplayName("Finds top N selling products excluding cancelled orders with deterministic tie-breaking")
    void shouldFindTopSellingProductsExcludingCancelledOrders() {
        Order order1 = Order.builder().status(OrderStatus.PAID).build();
        order1.addItem(OrderItem.builder().productId(1L).productNameSnapshot("Laptop")
                .quantity(2).subtotal(new BigDecimal("120.00")).build());
        order1.addItem(OrderItem.builder().productId(2L).productNameSnapshot("Monitor")
                .quantity(1).subtotal(new BigDecimal("200.00")).build());

        Order order2 = Order.builder().status(OrderStatus.COMPLETED).build();
        order2.addItem(OrderItem.builder().productId(1L).productNameSnapshot("Laptop")
                .quantity(1).subtotal(new BigDecimal("80.00")).build());
        order2.addItem(OrderItem.builder().productId(4L).productNameSnapshot("Mouse")
                .quantity(2).subtotal(new BigDecimal("100.00")).build());
        order2.addItem(OrderItem.builder().productId(3L).productNameSnapshot("   ")
                .quantity(2).subtotal(new BigDecimal("100.00")).build());

        Order cancelledOrder = Order.builder().status(OrderStatus.CANCELLED).build();
        cancelledOrder.addItem(OrderItem.builder().productId(99L).productNameSnapshot("VIP Cancelled")
                .quantity(10).subtotal(new BigDecimal("999999.00")).build());

        List<Order> orders = List.of(order1, order2, cancelledOrder);
        List<ProductSalesStat> top3 = service.findTopSellingProducts(orders, 3);

        assertEquals(3, top3.size());
        // Product 1 và 2 cùng revenue 200.00 -> Product 1 thắng vì quantity 3 > 1
        assertEquals(1L, top3.get(0).productId());
        assertEquals(3, top3.get(0).totalQuantitySold());
        assertEquals(0, new BigDecimal("200.00").compareTo(top3.get(0).totalRevenue()));

        assertEquals(2L, top3.get(1).productId());

        // Product 3 và 4 cùng revenue 100.00 và quantity 2 -> Product 3 thắng vì productId 3 < 4
        assertEquals(3L, top3.get(2).productId());
        assertEquals("UNKNOWN", top3.get(2).productName());

        assertThrows(IllegalArgumentException.class, () -> service.findTopSellingProducts(orders, 0));
        assertThrows(IllegalArgumentException.class, () -> service.findTopSellingProducts(orders, -2));
    }

    @Test
    @DisplayName("Groups orders by date and calculates monthly revenue in chronological order")
    void shouldGroupOrdersByDateAndCalculateMonthlyRevenue() {
        Order dec03 = Order.builder().status(OrderStatus.PAID)
                .totalAmount(new BigDecimal("300.00"))
                .createdAt(LocalDateTime.of(2026, 12, 3, 14, 0)).build();
        Order nov15 = Order.builder().status(OrderStatus.COMPLETED)
                .totalAmount(new BigDecimal("150.00"))
                .createdAt(LocalDateTime.of(2026, 11, 15, 9, 30)).build();
        Order dec01 = Order.builder().status(OrderStatus.PAID)
                .totalAmount(new BigDecimal("200.00"))
                .createdAt(LocalDateTime.of(2026, 12, 1, 8, 0)).build();
        Order decCancelled = Order.builder().status(OrderStatus.CANCELLED)
                .totalAmount(new BigDecimal("900.00"))
                .createdAt(LocalDateTime.of(2026, 12, 1, 10, 0)).build();
        Order missingDate = Order.builder().status(OrderStatus.PAID)
                .totalAmount(new BigDecimal("50.00"))
                .createdAt(null).build();

        List<Order> orders = List.of(dec03, nov15, dec01, decCancelled, missingDate);

        Map<LocalDate, List<Order>> byDate = service.groupOrdersByDate(orders);
        assertEquals(
                List.of(LocalDate.of(2026, 11, 15), LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 3)),
                new ArrayList<>(byDate.keySet()));
        assertEquals(2, byDate.get(LocalDate.of(2026, 12, 1)).size());

        Map<YearMonth, BigDecimal> monthly = service.calculateMonthlyRevenue(orders);
        assertEquals(
                List.of(YearMonth.of(2026, 11), YearMonth.of(2026, 12)),
                new ArrayList<>(monthly.keySet()));
        assertEquals(0, new BigDecimal("150.00").compareTo(monthly.get(YearMonth.of(2026, 11))));
        assertEquals(0, new BigDecimal("500.00").compareTo(monthly.get(YearMonth.of(2026, 12))));
    }

    @Test
    @DisplayName("Finds highest value non-cancelled order safely as Optional")
    void shouldFindHighestValueOrderSafely() {
        assertEquals(Optional.empty(), service.findHighestValueOrder(null));
        assertEquals(Optional.empty(), service.findHighestValueOrder(List.of()));

        Order cancelledHuge = Order.builder().orderCode("ORD-CANCEL")
                .status(OrderStatus.CANCELLED).totalAmount(new BigDecimal("999999.00")).build();
        Order nullAmount = Order.builder().orderCode("ORD-NULL")
                .status(OrderStatus.PAID).totalAmount(null).build();
        assertEquals(Optional.empty(), service.findHighestValueOrder(List.of(cancelledHuge, nullAmount)));

        Order small = Order.builder().orderCode("ORD-1")
                .status(OrderStatus.PAID).totalAmount(new BigDecimal("100.00")).build();
        Order highest = Order.builder().orderCode("ORD-2")
                .status(OrderStatus.COMPLETED).totalAmount(new BigDecimal("450.50")).build();

        Optional<Order> result = service.findHighestValueOrder(List.of(cancelledHuge, small, highest, nullAmount));
        assertTrue(result.isPresent());
        assertEquals("ORD-2", result.orElseThrow().getOrderCode());
    }

    @Test
    @DisplayName("Builds complete summary report and handles null/empty/dirty input without NPE")
    void shouldBuildSummaryReportAndHandleNullOrDirtyInputsSafely() {
        assertThrows(IllegalArgumentException.class, () -> service.buildSummaryReport(null, 0));

        OrderSummaryReport emptyReport = service.buildSummaryReport(null, 5);
        assertEquals(0L, emptyReport.totalOrders());
        assertEquals(0, BigDecimal.ZERO.compareTo(emptyReport.totalGrossRevenue()));
        assertTrue(emptyReport.orderCountByStatus().isEmpty());
        assertTrue(emptyReport.revenueByStatus().isEmpty());
        assertTrue(emptyReport.topSellingProducts().isEmpty());

        Order nullItemsOrder = Order.builder()
                .status(OrderStatus.PENDING)
                .totalAmount(new BigDecimal("100.00"))
                .orderItems(null)
                .build();

        Order nullStatusOrder = Order.builder()
                .status(null)
                .totalAmount(new BigDecimal("999.00"))
                .orderItems(null)
                .build();

        Order dirtyItemsOrder = Order.builder()
                .status(OrderStatus.PAID)
                .totalAmount(new BigDecimal("250.00"))
                .orderItems(Arrays.asList(
                        null,
                        OrderItem.builder().productId(null).quantity(1).subtotal(new BigDecimal("50.00")).build(),
                        OrderItem.builder().productId(10L).productNameSnapshot("Keyboard").quantity(null).subtotal(null).build()))
                .build();

        Order cancelledOrder = Order.builder()
                .status(OrderStatus.CANCELLED)
                .totalAmount(new BigDecimal("500.00"))
                .build();

        List<Order> dirtyOrders = Arrays.asList(null, nullItemsOrder, nullStatusOrder, dirtyItemsOrder, cancelledOrder);
        OrderSummaryReport report = service.buildSummaryReport(dirtyOrders, 3);

        assertEquals(4L, report.totalOrders());
        assertEquals(0, new BigDecimal("350.00").compareTo(report.totalGrossRevenue()));
        assertEquals(1L, report.orderCountByStatus().get(OrderStatus.PAID));
        assertEquals(1, report.topSellingProducts().size());
        assertEquals(10L, report.topSellingProducts().get(0).productId());
        assertEquals(0, report.topSellingProducts().get(0).totalQuantitySold());
        assertEquals(0, BigDecimal.ZERO.compareTo(report.topSellingProducts().get(0).totalRevenue()));
        assertThrows(UnsupportedOperationException.class,
                () -> report.revenueByStatus().put(OrderStatus.PAID, BigDecimal.ONE));
        assertThrows(UnsupportedOperationException.class,
                () -> report.orderCountByStatus().put(OrderStatus.PAID, 99L));
    }
}
