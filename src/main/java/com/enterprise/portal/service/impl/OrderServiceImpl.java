package com.enterprise.portal.service.impl;

import com.enterprise.portal.aop.RateLimitAspect;
import com.enterprise.portal.dto.request.CancelOrderRequest;
import com.enterprise.portal.dto.request.OrderItemRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.request.UpdateOrderStatusRequest;
import com.enterprise.portal.dto.response.OrderResponse;
import com.enterprise.portal.entity.mysql.Order;
import com.enterprise.portal.entity.mysql.OrderItem;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.event.OrderCreatedEvent;
import com.enterprise.portal.event.OrderStatusChangedEvent;
import com.enterprise.portal.event.ProductCacheInvalidationEvent;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.OrderRepository;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.security.PortalUserDetails;
import com.enterprise.portal.service.OrderMapper;
import com.enterprise.portal.service.OrderService;
import com.enterprise.portal.service.StockDeductionStrategy;
import com.enterprise.portal.util.TraceIdFilter;
import jakarta.persistence.OptimisticLockException;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.time.Instant;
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
import org.slf4j.MDC;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Transactional order command service handling high-concurrency order placement,
 * backoffice status transitions, atomic cancellation stock restoration, and post-commit domain events.
 */
@Service
@RequiredArgsConstructor
public class OrderServiceImpl implements OrderService {

    public static final int MAX_OPTIMISTIC_RETRIES = 5;

    private static final Logger log = LoggerFactory.getLogger(OrderServiceImpl.class);
    private static final int MAX_CUSTOMER_NAME_LENGTH = 100;
    // Khớp đúng ngưỡng tối đa của cột DECIMAL(15, 2) trên MySQL để chặn lỗi tràn số thành 400 thay vì 500
    private static final BigDecimal MAX_MONETARY_AMOUNT = new BigDecimal("9999999999999.99");
    private static final DateTimeFormatter ORDER_CODE_DATE_FORMAT = DateTimeFormatter.BASIC_ISO_DATE;

    private final ProductRepository productRepository;
    private final OrderRepository orderRepository;
    private final OrderMapper orderMapper;
    private final TransactionTemplate transactionTemplate;
    private final ApplicationEventPublisher eventPublisher;

    @Override
    public OrderResponse placeOrder(PlaceOrderRequest request, Long customerId, String customerName) {
        return placeOrder(request, customerId, customerName, StockDeductionStrategy.ATOMIC_CONDITIONAL_UPDATE, null);
    }

    @Override
    public OrderResponse placeOrderWithIdempotencyKey(
            PlaceOrderRequest request,
            Long customerId,
            String customerName,
            String idempotencyKey) {
        return placeOrder(
                request,
                customerId,
                customerName,
                StockDeductionStrategy.ATOMIC_CONDITIONAL_UPDATE,
                idempotencyKey);
    }

    @Override
    public OrderResponse placeOrder(
            PlaceOrderRequest request,
            Long customerId,
            String customerName,
            StockDeductionStrategy strategy) {
        return placeOrder(request, customerId, customerName, strategy, null);
    }

    private OrderResponse placeOrder(
            PlaceOrderRequest request,
            Long customerId,
            String customerName,
            StockDeductionStrategy strategy,
            String idempotencyKey) {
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
                    placeOrderWithAtomicUpdate(sortedQuantities, customerId, normalizedCustomerName, idempotencyKey);
            case PESSIMISTIC_LOCK ->
                    placeOrderWithPessimisticLock(sortedQuantities, customerId, normalizedCustomerName, idempotencyKey);
            case OPTIMISTIC_LOCK ->
                    placeOrderWithOptimisticLock(sortedQuantities, customerId, normalizedCustomerName, idempotencyKey);
        };
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OrderResponse updateOrderStatus(
            Long orderId,
            UpdateOrderStatusRequest request,
            String actorUsername,
            String actorRole) {
        if (orderId == null || orderId <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Order ID must be positive");
        }
        if (request == null || request.targetStatus() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Target order status is required");
        }
        // Chặn chuyển sang CANCELLED qua endpoint status để mọi luồng hủy bắt buộc đi qua cancelOrder có hoàn kho
        if (request.targetStatus() == OrderStatus.CANCELLED) {
            throw new BusinessException(
                    ErrorCode.INVALID_ORDER_STATUS_TRANSITION,
                    "Use the dedicated cancel endpoint to cancel orders and restore stock");
        }

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND, "Order not found: " + orderId));

        OrderStatus previousStatus = order.getStatus();
        OrderStatus targetStatus = request.targetStatus();
        if (!previousStatus.canTransitionTo(targetStatus)) {
            throw new BusinessException(
                    ErrorCode.INVALID_ORDER_STATUS_TRANSITION,
                    "Cannot transition order " + orderId + " from " + previousStatus + " to " + targetStatus);
        }

        order.setStatus(targetStatus);
        Order savedOrder = orderRepository.saveAndFlush(order);
        // Nạp sẵn orderItems trong cùng transaction để OrderMapper đọc an toàn khi tắt open-in-view
        savedOrder.getOrderItems().size();

        eventPublisher.publishEvent(new OrderStatusChangedEvent(
                savedOrder.getId(),
                savedOrder.getOrderCode(),
                previousStatus,
                targetStatus,
                normalizeReason(request.reason()),
                normalizeActor(actorUsername, "system"),
                normalizeActor(actorRole, ""),
                MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY),
                Instant.now()));

        return orderMapper.toResponse(savedOrder);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OrderResponse cancelOrder(
            Long orderId,
            CancelOrderRequest request,
            Long actorUserId,
            String actorUsername,
            String actorRole,
            boolean privilegedActor) {
        if (orderId == null || orderId <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Order ID must be positive");
        }
        if (actorUserId == null || actorUserId <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Actor user ID must be positive");
        }

        // Khóa độc quyền dòng orders.id để nhiều yêu cầu hủy đồng thời chỉ cho phép đúng 1 luồng hoàn kho
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND, "Order not found: " + orderId));

        // chặn IDOR phía server: CUSTOMER chỉ được hủy đơn do chính mình tạo
        if (!privilegedActor && !order.getCustomerId().equals(actorUserId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "You are not allowed to cancel this order");
        }

        OrderStatus previousStatus = order.getStatus();
        if (!previousStatus.canTransitionTo(OrderStatus.CANCELLED)) {
            throw new BusinessException(
                    ErrorCode.INVALID_ORDER_STATUS_TRANSITION,
                    "Cannot cancel order " + orderId + " in status " + previousStatus);
        }

        order.setStatus(OrderStatus.CANCELLED);
        Order savedOrder = orderRepository.saveAndFlush(order);

        // Gom và sắp xếp productId tăng dần bằng TreeMap để cùng thứ tự khóa với luồng đặt đơn, tránh Deadlock
        Map<Long, Integer> restoreQuantities = new TreeMap<>();
        for (OrderItem item : savedOrder.getOrderItems()) {
            restoreQuantities.merge(item.getProductId(), item.getQuantity(), Math::addExact);
        }

        // Dựng DTO trước khi adjustStockAtomically (clearAutomatically=true) xóa Persistence Context
        OrderResponse response = orderMapper.toResponse(savedOrder);

        LocalDateTime now = LocalDateTime.now();
        for (Map.Entry<Long, Integer> entry : restoreQuantities.entrySet()) {
            Long productId = entry.getKey();
            int quantity = entry.getValue();
            int updatedRows = productRepository.adjustStockAtomically(
                    productId,
                    quantity,
                    ProductStatus.ACTIVE,
                    ProductStatus.OUT_OF_STOCK,
                    ProductStatus.DISCONTINUED,
                    now);
            if (updatedRows == 0) {
                log.warn("Product not found during stock restoration on cancel: orderId={}, productId={}, quantity={}",
                        orderId, productId, quantity);
            }
        }

        eventPublisher.publishEvent(new OrderStatusChangedEvent(
                savedOrder.getId(),
                savedOrder.getOrderCode(),
                previousStatus,
                OrderStatus.CANCELLED,
                normalizeReason(request == null ? null : request.reason()),
                normalizeActor(actorUsername, "system"),
                normalizeActor(actorRole, ""),
                MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY),
                Instant.now()));
        // Xóa cache tồn kho cho các sản phẩm vừa được hoàn kho sau khi transaction hủy đơn commit
        eventPublisher.publishEvent(ProductCacheInvalidationEvent.of(restoreQuantities.keySet()));

        return response;
    }

    private OrderResponse placeOrderWithAtomicUpdate(
            Map<Long, Integer> sortedQuantities,
            Long customerId,
            String customerName,
            String idempotencyKey) {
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
                    // ném BusinessException để rollback toàn bộ các sản phẩm đã trừ trước đó trong cùng đơn
                    throw resolveAtomicDeductionFailure(productId);
                }
            }

            return persistOrder(sortedQuantities, productSnapshots, customerId, customerName, idempotencyKey);
        });
    }

    private OrderResponse placeOrderWithPessimisticLock(
            Map<Long, Integer> sortedQuantities,
            Long customerId,
            String customerName,
            String idempotencyKey) {
        return executeInTransaction(() -> {
            // khóa độc quyền (SELECT ... FOR UPDATE ORDER BY id ASC) giữ thứ tự productId tăng dần chống Deadlock
            List<Product> lockedProducts = productRepository.findAllByIdInForUpdate(sortedQuantities.keySet());
            Map<Long, Product> productMap = toProductMap(lockedProducts);

            deductFromLoadedProducts(sortedQuantities, productMap);
            productRepository.saveAllAndFlush(lockedProducts);

            return persistOrder(sortedQuantities, productMap, customerId, customerName, idempotencyKey);
        });
    }

    private OrderResponse placeOrderWithOptimisticLock(
            Map<Long, Integer> sortedQuantities,
            Long customerId,
            String customerName,
            String idempotencyKey) {
        RuntimeException lastConflict = null;
        // mỗi lần retry mở transaction độc lập để đọc lại @Version mới nhất từ MySQL thay vì dùng L1 cache cũ
        for (int attempt = 1; attempt <= MAX_OPTIMISTIC_RETRIES; attempt++) {
            try {
                return executeInTransaction(() -> {
                    Map<Long, Product> productMap = toProductMap(
                            productRepository.findAllById(sortedQuantities.keySet()));
                    List<Product> modifiedProducts = deductFromLoadedProducts(sortedQuantities, productMap);
                    // Ép Hibernate chạy UPDATE ... WHERE id = ? AND version = ? ngay trong khối try/catch của lần thử này
                    productRepository.saveAllAndFlush(modifiedProducts);
                    return persistOrder(sortedQuantities, productMap, customerId, customerName, idempotencyKey);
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
            String customerName,
            String idempotencyKey) {
        Order order = Order.builder()
                .orderCode(generateOrderCode())
                .idempotencyKey(idempotencyKey)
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
            if (orderItem.getSubtotal().compareTo(MAX_MONETARY_AMOUNT) > 0) {
                throw new BusinessException(
                        ErrorCode.VALIDATION_ERROR,
                        "Order item subtotal exceeds maximum supported amount");
            }
            order.addItem(orderItem);
        }
        order.recalculateTotalAmount();
        if (order.getTotalAmount().compareTo(MAX_MONETARY_AMOUNT) > 0) {
            throw new BusinessException(
                    ErrorCode.VALIDATION_ERROR,
                    "Order total amount exceeds maximum supported amount");
        }

        Order savedOrder = orderRepository.saveAndFlush(order);
        // Phát event trong transaction để OrderLifecycleEventListener chỉ chạy ở pha AFTER_COMMIT
        eventPublisher.publishEvent(buildOrderCreatedEvent(savedOrder, customerName));
        // Xóa cache tồn kho cũ cho các sản phẩm trong đơn sau khi transaction đặt hàng commit
        eventPublisher.publishEvent(ProductCacheInvalidationEvent.of(sortedQuantities.keySet()));
        return orderMapper.toResponse(savedOrder);
    }

    private OrderCreatedEvent buildOrderCreatedEvent(Order savedOrder, String fallbackCustomerName) {
        String actorUsername = fallbackCustomerName;
        String actorRole = Role.ROLE_CUSTOMER;

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof PortalUserDetails principal) {
            actorUsername = principal.getUsername();
            actorRole = String.join(",", principal.getRoleCodes());
        }

        return new OrderCreatedEvent(
                savedOrder.getId(),
                savedOrder.getOrderCode(),
                savedOrder.getCustomerId(),
                savedOrder.getCustomerName(),
                savedOrder.getTotalAmount(),
                actorUsername,
                actorRole,
                resolveClientIp(),
                MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY),
                Instant.now());
    }

    private static String resolveClientIp() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servletAttributes) {
            HttpServletRequest request = servletAttributes.getRequest();
            String ip = RateLimitAspect.extractClientIp(request);
            return "unknown".equals(ip) ? null : ip;
        }
        return null;
    }

    private static String normalizeReason(String reason) {
        if (reason == null) {
            return null;
        }
        String stripped = reason.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    private static String normalizeActor(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return value.strip();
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
