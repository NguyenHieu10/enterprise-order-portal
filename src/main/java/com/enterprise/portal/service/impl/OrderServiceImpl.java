package com.enterprise.portal.service.impl;

import com.enterprise.portal.dto.request.OrderItemRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.response.OrderResponse;
import com.enterprise.portal.entity.mysql.Order;
import com.enterprise.portal.entity.mysql.OrderItem;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.OrderRepository;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.service.OrderMapper;
import com.enterprise.portal.service.OrderService;
import com.enterprise.portal.service.StockDeductionStrategy;
import jakarta.persistence.OptimisticLockException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * High-concurrency order placement service supporting atomic conditional update,
 * deadlock-free pessimistic locking, and bounded-retry optimistic locking.
 */
@Service
@RequiredArgsConstructor
public class OrderServiceImpl implements OrderService {

    public static final int MAX_OPTIMISTIC_RETRIES = 5;

    private static final Logger log = LoggerFactory.getLogger(OrderServiceImpl.class);
    private static final int MAX_CUSTOMER_NAME_LENGTH = 100;
    private static final DateTimeFormatter ORDER_CODE_DATE_FORMAT = DateTimeFormatter.BASIC_ISO_DATE;

    private final ProductRepository productRepository;
    private final OrderRepository orderRepository;
    private final OrderMapper orderMapper;
    private final TransactionTemplate transactionTemplate;

    @Override
    public OrderResponse placeOrder(PlaceOrderRequest request, Long customerId, String customerName) {
        return placeOrder(request, customerId, customerName, StockDeductionStrategy.ATOMIC_CONDITIONAL_UPDATE);
    }

    @Override
    public OrderResponse placeOrder(
            PlaceOrderRequest request,
            Long customerId,
            String customerName,
            StockDeductionStrategy strategy) {
        // Không đặt @Transactional ở hàm ngoài để nhánh OPTIMISTIC_LOCK có thể mở transaction độc lập sạch sẽ mỗi lần retry
        if (request == null || request.items() == null || request.items().isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Order must contain at least one item");
        }
        if (customerId == null || customerId <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "customerId must be positive");
        }
        if (customerName == null || customerName.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "customerName must not be blank");
        }
        if (strategy == null) {
            throw new IllegalArgumentException("strategy must not be null");
        }

        String normalizedCustomerName = customerName.strip();
        if (normalizedCustomerName.length() > MAX_CUSTOMER_NAME_LENGTH) {
            normalizedCustomerName = normalizedCustomerName.substring(0, MAX_CUSTOMER_NAME_LENGTH);
        }

        // Gom trùng productId và sắp xếp tăng dần bằng TreeMap (Lock Ordering) để triệt tiêu Circular Wait / Deadlock
        Map<Long, Integer> sortedQuantities = mergeAndSortItems(request.items());

        return switch (strategy) {
            case ATOMIC_CONDITIONAL_UPDATE ->
                    placeOrderWithAtomicUpdate(sortedQuantities, customerId, normalizedCustomerName);
            case PESSIMISTIC_LOCK ->
                    placeOrderWithPessimisticLock(sortedQuantities, customerId, normalizedCustomerName);
            case OPTIMISTIC_LOCK ->
                    placeOrderWithOptimisticLock(sortedQuantities, customerId, normalizedCustomerName);
        };
    }

    private OrderResponse placeOrderWithAtomicUpdate(
            Map<Long, Integer> sortedQuantities,
            Long customerId,
            String customerName) {
        return executeInTransaction(() -> {
            Map<Long, Product> productSnapshots = toProductMap(productRepository.findAllById(sortedQuantities.keySet()));
            validateProductsExistAndAvailable(sortedQuantities.keySet(), productSnapshots);

            LocalDateTime now = LocalDateTime.now();
            for (Map.Entry<Long, Integer> entry : sortedQuantities.entrySet()) {
                Long productId = entry.getKey();
                int quantity = entry.getValue();
                int updatedRows = productRepository.deductStockAtomically(
                        productId,
                        quantity,
                        ProductStatus.ACTIVE,
                        ProductStatus.OUT_OF_STOCK,
                        now);
                if (updatedRows == 0) {
                    // Ném BusinessException làm rollback nguyên tử toàn bộ các sản phẩm đã trừ trước đó trong cùng đơn
                    throw resolveAtomicDeductionFailure(productId);
                }
            }

            return persistOrder(sortedQuantities, productSnapshots, customerId, customerName);
        });
    }

    private OrderResponse placeOrderWithPessimisticLock(
            Map<Long, Integer> sortedQuantities,
            Long customerId,
            String customerName) {
        return executeInTransaction(() -> {
            List<Product> lockedProducts = productRepository.findAllByIdInForUpdate(sortedQuantities.keySet());
            Map<Long, Product> productMap = toProductMap(lockedProducts);

            deductFromLoadedProducts(sortedQuantities, productMap);
            productRepository.saveAllAndFlush(lockedProducts);

            return persistOrder(sortedQuantities, productMap, customerId, customerName);
        });
    }

    private OrderResponse placeOrderWithOptimisticLock(
            Map<Long, Integer> sortedQuantities,
            Long customerId,
            String customerName) {
        RuntimeException lastConflict = null;
        for (int attempt = 1; attempt <= MAX_OPTIMISTIC_RETRIES; attempt++) {
            try {
                return executeInTransaction(() -> {
                    Map<Long, Product> productMap = toProductMap(
                            productRepository.findAllById(sortedQuantities.keySet()));
                    List<Product> modifiedProducts = deductFromLoadedProducts(sortedQuantities, productMap);
                    // Ép Hibernate chạy UPDATE ... WHERE id = ? AND version = ? ngay trong khối try/catch của lần thử này
                    productRepository.saveAllAndFlush(modifiedProducts);
                    return persistOrder(sortedQuantities, productMap, customerId, customerName);
                });
            } catch (ObjectOptimisticLockingFailureException | OptimisticLockException | CannotAcquireLockException ex) {
                lastConflict = ex;
                log.debug("Optimistic lock conflict on order placement: attempt={}/{}, customerId={}",
                        attempt, MAX_OPTIMISTIC_RETRIES, customerId);
                if (attempt < MAX_OPTIMISTIC_RETRIES) {
                    pauseBrieflyBeforeRetry(attempt, ex);
                }
            }
        }
        throw new BusinessException(
                ErrorCode.CONCURRENT_MODIFICATION,
                "Product inventory was updated concurrently; please retry your order",
                lastConflict);
    }

    private Map<Long, Integer> mergeAndSortItems(List<OrderItemRequest> items) {
        Map<Long, Integer> merged = new TreeMap<>();
        for (OrderItemRequest item : items) {
            if (item == null || item.productId() == null || item.productId() <= 0) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Product ID must be positive");
            }
            if (item.quantity() == null || item.quantity() <= 0) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Quantity must be positive");
            }
            try {
                merged.merge(item.productId(), item.quantity(), Math::addExact);
            } catch (ArithmeticException ex) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Total quantity exceeds maximum limit", ex);
            }
        }
        return merged;
    }

    private Map<Long, Product> toProductMap(List<Product> products) {
        return products.stream()
                .collect(Collectors.toMap(Product::getId, Function.identity(), (existing, replacement) -> existing));
    }

    private void validateProductsExistAndAvailable(
            Iterable<Long> sortedIds,
            Map<Long, Product> productMap) {
        for (Long productId : sortedIds) {
            Product product = productMap.get(productId);
            if (product == null) {
                throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND, "Product not found: " + productId);
            }
            if (product.getStatus() == ProductStatus.DISCONTINUED) {
                throw new BusinessException(
                        ErrorCode.PRODUCT_NOT_AVAILABLE,
                        "Product is discontinued and cannot be ordered: " + productId);
            }
        }
    }

    private List<Product> deductFromLoadedProducts(
            Map<Long, Integer> sortedQuantities,
            Map<Long, Product> productMap) {
        List<Product> modified = new ArrayList<>(sortedQuantities.size());
        for (Map.Entry<Long, Integer> entry : sortedQuantities.entrySet()) {
            Long productId = entry.getKey();
            int quantity = entry.getValue();
            Product product = productMap.get(productId);
            if (product == null) {
                throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND, "Product not found: " + productId);
            }
            if (product.getStatus() == ProductStatus.DISCONTINUED) {
                throw new BusinessException(
                        ErrorCode.PRODUCT_NOT_AVAILABLE,
                        "Product is discontinued and cannot be ordered: " + productId);
            }
            int currentStock = product.getStock() != null ? product.getStock() : 0;
            if (product.getStatus() != ProductStatus.ACTIVE || currentStock < quantity) {
                throw new BusinessException(
                        ErrorCode.INSUFFICIENT_STOCK,
                        "Insufficient stock for product " + productId);
            }
            int remainingStock = currentStock - quantity;
            product.setStock(remainingStock);
            if (remainingStock == 0) {
                product.setStatus(ProductStatus.OUT_OF_STOCK);
            }
            modified.add(product);
        }
        return modified;
    }

    private BusinessException resolveAtomicDeductionFailure(Long productId) {
        Product latest = productRepository.findById(productId).orElse(null);
        if (latest == null) {
            return new BusinessException(ErrorCode.PRODUCT_NOT_FOUND, "Product not found: " + productId);
        }
        if (latest.getStatus() == ProductStatus.DISCONTINUED) {
            return new BusinessException(
                    ErrorCode.PRODUCT_NOT_AVAILABLE,
                    "Product is discontinued and cannot be ordered: " + productId);
        }
        return new BusinessException(
                ErrorCode.INSUFFICIENT_STOCK,
                "Insufficient stock for product " + productId);
    }

    private OrderResponse persistOrder(
            Map<Long, Integer> sortedQuantities,
            Map<Long, Product> productSnapshots,
            Long customerId,
            String customerName) {
        Order order = Order.builder()
                .orderCode(generateOrderCode())
                .customerId(customerId)
                .customerName(customerName)
                .status(OrderStatus.PENDING)
                .totalAmount(BigDecimal.ZERO)
                .build();

        // Luôn lấy snapshot tên và đơn giá từ MySQL thay vì tin giá từ client (chống price tampering)
        for (Map.Entry<Long, Integer> entry : sortedQuantities.entrySet()) {
            Product product = productSnapshots.get(entry.getKey());
            OrderItem orderItem = OrderItem.builder()
                    .productId(product.getId())
                    .productNameSnapshot(product.getName())
                    .unitPrice(product.getPrice())
                    .quantity(entry.getValue())
                    .build();
            orderItem.calculateSubtotal();
            order.addItem(orderItem);
        }
        order.recalculateTotalAmount();

        Order savedOrder = orderRepository.saveAndFlush(order);
        return orderMapper.toResponse(savedOrder);
    }

    private OrderResponse executeInTransaction(Supplier<OrderResponse> action) {
        OrderResponse result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("Order placement transaction returned null");
        }
        return result;
    }

    private static String generateOrderCode() {
        String datePart = ORDER_CODE_DATE_FORMAT.format(LocalDate.now());
        String randomPart = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT);
        return "ORD-" + datePart + "-" + randomPart;
    }

    private static void pauseBrieflyBeforeRetry(int attempt, RuntimeException conflict) {
        try {
            // Cộng thêm jitter ngẫu nhiên để giãn pha các luồng retry, tránh lockstep Thundering Herd
            long backoffMs = 5L * attempt + ThreadLocalRandom.current().nextLong(1L, 10L);
            Thread.sleep(backoffMs);
        } catch (InterruptedException interruptedEx) {
            Thread.currentThread().interrupt();
            throw new BusinessException(
                    ErrorCode.CONCURRENT_MODIFICATION,
                    "Order placement retry was interrupted",
                    conflict);
        }
    }
}
