package com.enterprise.portal.service.report;

import com.enterprise.portal.entity.mysql.Order;
import com.enterprise.portal.entity.mysql.OrderItem;
import com.enterprise.portal.entity.mysql.OrderStatus;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

/**
 * In-memory order analytics and reporting calculations using Stream API,
 * {@link BigDecimal}, and {@link Optional}.
 */
@Service
public class OrderStatisticsService {

    private static final String UNKNOWN_PRODUCT_NAME = "UNKNOWN";

    public Map<OrderStatus, BigDecimal> calculateRevenueByStatus(List<Order> orders) {
        if (isNullOrEmpty(orders)) {
            return new EnumMap<>(OrderStatus.class);
        }
        return orders.stream()
                .filter(Objects::nonNull)
                .filter(order -> order.getStatus() != null)
                .collect(Collectors.groupingBy(Order::getStatus, () -> new EnumMap<>(OrderStatus.class),
                        Collectors.reducing(BigDecimal.ZERO, order -> safeAmount(order.getTotalAmount()),
                                BigDecimal::add)));
    }

    public Map<OrderStatus, Long> countOrdersByStatus(List<Order> orders) {
        if (isNullOrEmpty(orders)) {
            return new EnumMap<>(OrderStatus.class);
        }
        return orders.stream()
                .filter(Objects::nonNull)
                .filter(order -> order.getStatus() != null)
                .collect(Collectors.groupingBy(Order::getStatus, () -> new EnumMap<>(OrderStatus.class),
                        Collectors.counting()));
    }

    public List<ProductSalesStat> findTopSellingProducts(List<Order> orders, int topN) {
        requirePositiveTopN(topN);
        if (isNullOrEmpty(orders)) {
            return List.of();
        }
        Map<Long, ProductSalesStat> statsByProduct = orders.stream()
                .filter(Objects::nonNull)
                .filter(OrderStatisticsService::isCountableOrder)
                .flatMap(order -> Stream.ofNullable(order.getOrderItems()).flatMap(Collection::stream))
                .filter(Objects::nonNull)
                .filter(item -> item.getProductId() != null)
                .collect(Collectors.toMap(
                        OrderItem::getProductId,
                        OrderStatisticsService::toProductSalesStat,
                        OrderStatisticsService::mergeProductSalesStat));

        Comparator<ProductSalesStat> rankingOrder = Comparator
                .comparing(ProductSalesStat::totalRevenue, Comparator.reverseOrder())
                .thenComparing(ProductSalesStat::totalQuantitySold, Comparator.reverseOrder())
                .thenComparing(ProductSalesStat::productId);
        return statsByProduct.values().stream()
                .sorted(rankingOrder)
                .limit(topN)
                .toList();
    }

    public Map<LocalDate, List<Order>> groupOrdersByDate(List<Order> orders) {
        if (isNullOrEmpty(orders)) {
            return new TreeMap<>();
        }
        return orders.stream()
                .filter(Objects::nonNull)
                .filter(order -> order.getCreatedAt() != null)
                .collect(Collectors.groupingBy(o -> o.getCreatedAt().toLocalDate(), TreeMap::new, Collectors.toList()));
    }

    public Map<YearMonth, BigDecimal> calculateMonthlyRevenue(List<Order> orders) {
        if (isNullOrEmpty(orders)) {
            return new TreeMap<>();
        }
        return orders.stream()
                .filter(Objects::nonNull)
                .filter(OrderStatisticsService::isCountableOrder)
                .filter(order -> order.getCreatedAt() != null)
                .collect(Collectors.groupingBy(order -> YearMonth.from(order.getCreatedAt()), TreeMap::new, Collectors
                        .reducing(BigDecimal.ZERO, order -> safeAmount(order.getTotalAmount()), BigDecimal::add)));
    }

    public Optional<Order> findHighestValueOrder(List<Order> orders) {
        if (isNullOrEmpty(orders)) {
            return Optional.empty();
        }
        return orders.stream()
                .filter(Objects::nonNull)
                .filter(OrderStatisticsService::isCountableOrder)
                .filter(order -> order.getTotalAmount() != null)
                .max(Comparator.comparing(Order::getTotalAmount));
    }

    public OrderSummaryReport buildSummaryReport(List<Order> orders, int topN) {
        requirePositiveTopN(topN);
        if (isNullOrEmpty(orders)) {
            return new OrderSummaryReport(
                    0L,
                    BigDecimal.ZERO,
                    Collections.unmodifiableMap(new EnumMap<>(OrderStatus.class)),
                    Collections.unmodifiableMap(new EnumMap<>(OrderStatus.class)),
                    List.of());
        }
        long totalOrders = orders.stream().filter(Objects::nonNull).count();
        Map<OrderStatus, Long> orderCountByStatus = countOrdersByStatus(orders);
        Map<OrderStatus, BigDecimal> revenueByStatus = calculateRevenueByStatus(orders);
        // Cộng trực tiếp từ revenueByStatus (tối đa 6 trạng thái) để tránh duyệt lại orders và bảo đảm khớp sổ
        BigDecimal totalGrossRevenue = revenueByStatus.entrySet().stream()
                .filter(entry -> entry.getKey() != OrderStatus.CANCELLED)
                .map(Map.Entry::getValue)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return new OrderSummaryReport(
                totalOrders,
                totalGrossRevenue,
                Collections.unmodifiableMap(orderCountByStatus),
                Collections.unmodifiableMap(revenueByStatus),
                findTopSellingProducts(orders, topN));
    }

    private static boolean isNullOrEmpty(List<Order> orders) {
        return orders == null || orders.isEmpty();
    }

    // Bỏ cả đơn thiếu status lẫn đơn CANCELLED để totalGrossRevenue khớp 100% với revenueByStatus
    private static boolean isCountableOrder(Order order) {
        return order.getStatus() != null && order.getStatus() != OrderStatus.CANCELLED;
    }

    private static BigDecimal safeAmount(BigDecimal amount) {
        return amount != null ? amount : BigDecimal.ZERO;
    }

    private static void requirePositiveTopN(int topN) {
        if (topN <= 0) {
            throw new IllegalArgumentException("topN must be positive");
        }
    }

    private static ProductSalesStat toProductSalesStat(OrderItem item) {
        String name = normalizeProductName(item.getProductNameSnapshot());
        int quantity = item.getQuantity() != null ? item.getQuantity() : 0;
        BigDecimal revenue = safeAmount(item.getSubtotal());
        return new ProductSalesStat(item.getProductId(), name, quantity, revenue);
    }

    private static ProductSalesStat mergeProductSalesStat(ProductSalesStat first, ProductSalesStat second) {
        String name = !UNKNOWN_PRODUCT_NAME.equals(first.productName())
                ? first.productName()
                : second.productName();
        return new ProductSalesStat(
                first.productId(),
                name,
                first.totalQuantitySold() + second.totalQuantitySold(),
                first.totalRevenue().add(second.totalRevenue()));
    }

    private static String normalizeProductName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return UNKNOWN_PRODUCT_NAME;
        }
        return rawName.strip();
    }

}
