package com.enterprise.portal.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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
import com.enterprise.portal.event.OrderCreatedEvent;
import com.enterprise.portal.event.OrderStatusChangedEvent;
import com.enterprise.portal.event.ProductCacheInvalidationEvent;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.OrderRepository;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.service.OrderMapper;
import com.enterprise.portal.service.StockDeductionStrategy;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Pure JUnit 5 + Mockito unit tests covering Normal, Boundary, and Abnormal PCL cases
 * of {@link OrderServiceImpl} with zero Spring Context or external database dependency.
 */
@ExtendWith(MockitoExtension.class)
class OrderServiceImplUnitTest {

    @Mock
    private ProductRepository productRepository;

    @Mock
    private OrderRepository orderRepository;

    @Mock
    private OrderMapper orderMapper;

    @Mock
    private TransactionTemplate transactionTemplate;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private OrderServiceImpl orderService;

    @BeforeEach
    void setUp() {
        orderService = new OrderServiceImpl(
                productRepository,
                orderRepository,
                orderMapper,
                transactionTemplate,
                eventPublisher);

        // Giả lập TransactionTemplate thực thi callback trực tiếp trên RAM không cần DataSource
        lenient().when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(null);
        });
    }

    @Test
    @DisplayName("PCL-ORD-01: Rejects invalid placeOrder inputs before opening any transaction")
    void placeOrder_shouldRejectInvalidInputsBeforeOpeningTransaction() {
        PlaceOrderRequest validRequest = new PlaceOrderRequest(List.of(new OrderItemRequest(1L, 1)));

        assertBusinessError(
                () -> orderService.placeOrder(null, 1L, "Alice"),
                ErrorCode.VALIDATION_ERROR);
        assertBusinessError(
                () -> orderService.placeOrder(new PlaceOrderRequest(null), 1L, "Alice"),
                ErrorCode.VALIDATION_ERROR);
        assertBusinessError(
                () -> orderService.placeOrder(new PlaceOrderRequest(List.of()), 1L, "Alice"),
                ErrorCode.VALIDATION_ERROR);
        assertBusinessError(
                () -> orderService.placeOrder(validRequest, null, "Alice"),
                ErrorCode.VALIDATION_ERROR);
        assertBusinessError(
                () -> orderService.placeOrder(validRequest, 0L, "Alice"),
                ErrorCode.VALIDATION_ERROR);
        assertBusinessError(
                () -> orderService.placeOrder(validRequest, 1L, null),
                ErrorCode.VALIDATION_ERROR);
        assertBusinessError(
                () -> orderService.placeOrder(validRequest, 1L, "   "),
                ErrorCode.VALIDATION_ERROR);
        assertThatThrownBy(() -> orderService.placeOrder(validRequest, 1L, "Alice", null))
                .isInstanceOf(IllegalArgumentException.class);

        assertBusinessError(
                () -> orderService.placeOrder(new PlaceOrderRequest(Arrays.asList((OrderItemRequest) null)), 1L, "Alice"),
                ErrorCode.VALIDATION_ERROR);
        assertBusinessError(
                () -> orderService.placeOrder(new PlaceOrderRequest(List.of(new OrderItemRequest(0L, 1))), 1L, "Alice"),
                ErrorCode.VALIDATION_ERROR);
        assertBusinessError(
                () -> orderService.placeOrder(new PlaceOrderRequest(List.of(new OrderItemRequest(1L, 0))), 1L, "Alice"),
                ErrorCode.VALIDATION_ERROR);

        verifyNoInteractions(transactionTemplate, productRepository, orderRepository, orderMapper, eventPublisher);
    }

    @Test
    @DisplayName("PCL-ORD-02: Merges duplicate product IDs in ascending order, truncates customerName, and guards overflow")
    void placeOrder_shouldMergeSortTruncateAndRejectQuantityOverflow() {
        Product p1 = product(1L, "SKU-1", "Mouse", "100.00", 10, ProductStatus.ACTIVE);
        Product p2 = product(2L, "SKU-2", "Keyboard", "200.00", 10, ProductStatus.ACTIVE);
        when(productRepository.findAllById(Set.of(1L, 2L))).thenReturn(List.of(p2, p1));
        when(productRepository.deductStockAtomically(
                eq(1L), eq(1), eq(ProductStatus.ACTIVE), eq(ProductStatus.OUT_OF_STOCK), any(LocalDateTime.class)))
                .thenReturn(1);
        when(productRepository.deductStockAtomically(
                eq(2L), eq(5), eq(ProductStatus.ACTIVE), eq(ProductStatus.OUT_OF_STOCK), any(LocalDateTime.class)))
                .thenReturn(1);
        when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(inv -> {
            Order saved = inv.getArgument(0);
            saved.setId(77L);
            return saved;
        });
        OrderResponse expectedResponse = sampleOrderResponse(77L, OrderStatus.PENDING);
        when(orderMapper.toResponse(any(Order.class))).thenReturn(expectedResponse);

        String oversizedName = "  " + "A".repeat(120) + "  ";
        PlaceOrderRequest request = new PlaceOrderRequest(List.of(
                new OrderItemRequest(2L, 2),
                new OrderItemRequest(1L, 1),
                new OrderItemRequest(2L, 3)));

        OrderResponse result = orderService.placeOrder(request, 10L, oversizedName);
        assertThat(result).isSameAs(expectedResponse);

        // Lock Ordering bắt buộc trừ tồn kho theo productId tăng dần (1 trước, 2 sau với tổng qty=5)
        InOrder orderCheck = inOrder(productRepository);
        orderCheck.verify(productRepository).deductStockAtomically(
                eq(1L), eq(1), eq(ProductStatus.ACTIVE), eq(ProductStatus.OUT_OF_STOCK), any(LocalDateTime.class));
        orderCheck.verify(productRepository).deductStockAtomically(
                eq(2L), eq(5), eq(ProductStatus.ACTIVE), eq(ProductStatus.OUT_OF_STOCK), any(LocalDateTime.class));

        ArgumentCaptor<Order> orderCaptor = ArgumentCaptor.forClass(Order.class);
        verify(orderRepository).saveAndFlush(orderCaptor.capture());
        Order persisted = orderCaptor.getValue();
        assertThat(persisted.getCustomerName()).hasSize(100);
        assertThat(persisted.getTotalAmount()).isEqualByComparingTo("1100.00");

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, times(2)).publishEvent(eventCaptor.capture());
        assertThat(eventCaptor.getAllValues())
                .anySatisfy(e -> {
                    assertThat(e).isInstanceOf(OrderCreatedEvent.class);
                    OrderCreatedEvent createdEvent = (OrderCreatedEvent) e;
                    assertThat(createdEvent.orderId()).isEqualTo(77L);
                    assertThat(createdEvent.customerId()).isEqualTo(10L);
                    assertThat(createdEvent.totalAmount()).isEqualByComparingTo("1100.00");
                })
                .anySatisfy(e -> {
                    assertThat(e).isInstanceOf(ProductCacheInvalidationEvent.class);
                    assertThat(((ProductCacheInvalidationEvent) e).productIds()).containsExactlyInAnyOrder(1L, 2L);
                });

        // Tổng số lượng vượt trần Integer.MAX_VALUE phải dịch sang VALIDATION_ERROR thay vì 500 ArithmeticException
        PlaceOrderRequest overflowRequest = new PlaceOrderRequest(List.of(
                new OrderItemRequest(1L, Integer.MAX_VALUE),
                new OrderItemRequest(1L, 1)));
        assertBusinessError(
                () -> orderService.placeOrder(overflowRequest, 10L, "Alice"),
                ErrorCode.VALIDATION_ERROR);
    }

    @Test
    @DisplayName("Rejects order whose total amount overflows DECIMAL(15,2) with 400 VALIDATION_ERROR")
    void placeOrder_shouldRejectMonetaryTotalOverflowingDecimal15_2() {
        Product expensive = product(99L, "SKU-EXP", "Luxury Server", "999999999999.99", 50, ProductStatus.ACTIVE);
        when(productRepository.findAllById(any())).thenReturn(List.of(expensive));
        when(productRepository.deductStockAtomically(
                eq(99L), eq(20), eq(ProductStatus.ACTIVE), eq(ProductStatus.OUT_OF_STOCK), any(LocalDateTime.class)))
                .thenReturn(1);

        PlaceOrderRequest hugeTotalReq = new PlaceOrderRequest(List.of(new OrderItemRequest(99L, 20)));
        assertBusinessError(() -> orderService.placeOrder(hugeTotalReq, 1L, "Alice"), ErrorCode.VALIDATION_ERROR);
        verify(orderRepository, never()).saveAndFlush(any(Order.class));
        verifyNoInteractions(eventPublisher);
    }

    @Test
    @DisplayName("PCL-ORD-03: Resolves exact ErrorCode when atomic stock deduction updates zero rows")
    void placeOrderAtomic_shouldDistinguishDiscontinuedInsufficientStockAndDeletedProduct() {
        PlaceOrderRequest request = new PlaceOrderRequest(List.of(new OrderItemRequest(5L, 2)));
        Product activeSnapshot = product(5L, "SKU-5", "Monitor", "300.00", 5, ProductStatus.ACTIVE);
        when(productRepository.findAllById(Set.of(5L))).thenReturn(List.of(activeSnapshot));
        when(productRepository.deductStockAtomically(
                eq(5L), eq(2), eq(ProductStatus.ACTIVE), eq(ProductStatus.OUT_OF_STOCK), any(LocalDateTime.class)))
                .thenReturn(0);

        when(productRepository.findById(5L))
                .thenReturn(Optional.of(product(5L, "SKU-5", "Monitor", "300.00", 5, ProductStatus.DISCONTINUED)));
        assertBusinessError(() -> orderService.placeOrder(request, 1L, "Alice"), ErrorCode.PRODUCT_NOT_AVAILABLE);

        when(productRepository.findById(5L))
                .thenReturn(Optional.of(product(5L, "SKU-5", "Monitor", "300.00", 1, ProductStatus.ACTIVE)));
        assertBusinessError(() -> orderService.placeOrder(request, 1L, "Alice"), ErrorCode.INSUFFICIENT_STOCK);

        when(productRepository.findById(5L)).thenReturn(Optional.empty());
        assertBusinessError(() -> orderService.placeOrder(request, 1L, "Alice"), ErrorCode.PRODUCT_NOT_FOUND);

        verify(orderRepository, never()).saveAndFlush(any(Order.class));
        verifyNoInteractions(eventPublisher);
    }

    @Test
    @DisplayName("PCL-ORD-04: Optimistic lock retries cleanly and throws CONCURRENT_MODIFICATION after max attempts")
    void placeOrderOptimistic_shouldRetryAndFailAfterExhaustingMaxRetries() {
        PlaceOrderRequest request = new PlaceOrderRequest(List.of(new OrderItemRequest(1L, 1)));
        when(productRepository.findAllById(Set.of(1L)))
                .thenAnswer(inv -> List.of(product(1L, "SKU-1", "Laptop", "1000.00", 5, ProductStatus.ACTIVE)));

        // Trường hợp 1: Xung đột @Version ở lần 1, thành công ở lần 2
        ObjectOptimisticLockingFailureException conflict =
                new ObjectOptimisticLockingFailureException(Product.class, 1L);
        when(productRepository.saveAllAndFlush(any()))
                .thenThrow(conflict)
                .thenAnswer(inv -> inv.getArgument(0));
        when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(inv -> {
            Order saved = inv.getArgument(0);
            saved.setId(88L);
            return saved;
        });
        OrderResponse expected = sampleOrderResponse(88L, OrderStatus.PENDING);
        when(orderMapper.toResponse(any(Order.class))).thenReturn(expected);

        OrderResponse retriedResult = orderService.placeOrder(
                request, 1L, "Alice", StockDeductionStrategy.OPTIMISTIC_LOCK);
        assertThat(retriedResult).isSameAs(expected);
        verify(transactionTemplate, times(2)).execute(any());

        // Trường hợp 2: Cả 5 lần thử đều xung đột -> CONCURRENT_MODIFICATION giữ nguyên cause
        when(productRepository.saveAllAndFlush(any())).thenThrow(conflict);
        assertThatThrownBy(() -> orderService.placeOrder(
                request, 1L, "Alice", StockDeductionStrategy.OPTIMISTIC_LOCK))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException bizEx = (BusinessException) ex;
                    assertThat(bizEx.getErrorCode()).isEqualTo(ErrorCode.CONCURRENT_MODIFICATION);
                    assertThat(bizEx.getCause()).isSameAs(conflict);
                });
        verify(transactionTemplate, times(2 + OrderServiceImpl.MAX_OPTIMISTIC_RETRIES)).execute(any());
    }

    @Test
    @DisplayName("PCL-ORD-05: Rejects invalid updateOrderStatus inputs, CANCELLED shortcut, missing order, and illegal transitions")
    void updateOrderStatus_shouldRejectInvalidInputsCancelledShortcutAndIllegalTransitions() {
        UpdateOrderStatusRequest confirmReq = new UpdateOrderStatusRequest(OrderStatus.CONFIRMED, "ok");

        assertBusinessError(
                () -> orderService.updateOrderStatus(0L, confirmReq, "staff", "ROLE_STAFF"),
                ErrorCode.VALIDATION_ERROR);
        assertBusinessError(
                () -> orderService.updateOrderStatus(1L, null, "staff", "ROLE_STAFF"),
                ErrorCode.VALIDATION_ERROR);
        assertBusinessError(
                () -> orderService.updateOrderStatus(1L, new UpdateOrderStatusRequest(null, "x"), "staff", "ROLE_STAFF"),
                ErrorCode.VALIDATION_ERROR);
        assertBusinessError(
                () -> orderService.updateOrderStatus(
                        1L, new UpdateOrderStatusRequest(OrderStatus.CANCELLED, "skip"), "staff", "ROLE_STAFF"),
                ErrorCode.INVALID_ORDER_STATUS_TRANSITION);

        when(orderRepository.findByIdForUpdate(404L)).thenReturn(Optional.empty());
        assertBusinessError(
                () -> orderService.updateOrderStatus(404L, confirmReq, "staff", "ROLE_STAFF"),
                ErrorCode.ORDER_NOT_FOUND);

        Order completedOrder = orderWithStatus(10L, 100L, OrderStatus.COMPLETED);
        when(orderRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(completedOrder));
        assertBusinessError(
                () -> orderService.updateOrderStatus(
                        10L, new UpdateOrderStatusRequest(OrderStatus.PAID, "invalid"), "staff", "ROLE_STAFF"),
                ErrorCode.INVALID_ORDER_STATUS_TRANSITION);

        verify(orderRepository, never()).saveAndFlush(any(Order.class));
        verifyNoInteractions(eventPublisher);
    }

    @Test
    @DisplayName("PCL-ORD-06: Transitions order status validly and publishes OrderStatusChangedEvent")
    void updateOrderStatus_shouldPersistValidTransitionAndPublishEvent() {
        Order pendingOrder = orderWithStatus(15L, 100L, OrderStatus.PENDING);
        when(orderRepository.findByIdForUpdate(15L)).thenReturn(Optional.of(pendingOrder));
        when(orderRepository.saveAndFlush(pendingOrder)).thenReturn(pendingOrder);
        OrderResponse expected = sampleOrderResponse(15L, OrderStatus.CONFIRMED);
        when(orderMapper.toResponse(pendingOrder)).thenReturn(expected);

        OrderResponse result = orderService.updateOrderStatus(
                15L,
                new UpdateOrderStatusRequest(OrderStatus.CONFIRMED, "  Verified stock  "),
                "  staff_ops  ",
                "  ROLE_STAFF  ");

        assertThat(result).isSameAs(expected);
        assertThat(pendingOrder.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
        verify(orderRepository).saveAndFlush(pendingOrder);

        ArgumentCaptor<OrderStatusChangedEvent> eventCaptor = ArgumentCaptor.forClass(OrderStatusChangedEvent.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        OrderStatusChangedEvent event = eventCaptor.getValue();
        assertThat(event.orderId()).isEqualTo(15L);
        assertThat(event.previousStatus()).isEqualTo(OrderStatus.PENDING);
        assertThat(event.newStatus()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(event.reason()).isEqualTo("Verified stock");
        assertThat(event.actorUsername()).isEqualTo("staff_ops");
        assertThat(event.actorRole()).isEqualTo("ROLE_STAFF");
    }

    @Test
    @DisplayName("PCL-ORD-07: Enforces IDOR ownership check and non-cancellable statuses on cancelOrder")
    void cancelOrder_shouldRejectNonOwnerCustomerAndNonCancellableStatuses() {
        CancelOrderRequest cancelReq = new CancelOrderRequest("changed mind");

        assertBusinessError(
                () -> orderService.cancelOrder(0L, cancelReq, 100L, "cust", "ROLE_CUSTOMER", false),
                ErrorCode.VALIDATION_ERROR);
        assertBusinessError(
                () -> orderService.cancelOrder(1L, cancelReq, 0L, "cust", "ROLE_CUSTOMER", false),
                ErrorCode.VALIDATION_ERROR);

        when(orderRepository.findByIdForUpdate(404L)).thenReturn(Optional.empty());
        assertBusinessError(
                () -> orderService.cancelOrder(404L, cancelReq, 100L, "cust", "ROLE_CUSTOMER", false),
                ErrorCode.ORDER_NOT_FOUND);

        // Chặn IDOR: khách 999 cố hủy đơn của khách 100
        Order ownerOrder = orderWithStatus(21L, 100L, OrderStatus.PENDING);
        when(orderRepository.findByIdForUpdate(21L)).thenReturn(Optional.of(ownerOrder));
        assertBusinessError(
                () -> orderService.cancelOrder(21L, cancelReq, 999L, "intruder", "ROLE_CUSTOMER", false),
                ErrorCode.FORBIDDEN);

        // Không được hủy đơn đã SHIPPING hoặc COMPLETED kể cả với Staff/Admin
        Order shippingOrder = orderWithStatus(22L, 100L, OrderStatus.SHIPPING);
        when(orderRepository.findByIdForUpdate(22L)).thenReturn(Optional.of(shippingOrder));
        assertBusinessError(
                () -> orderService.cancelOrder(22L, cancelReq, 1L, "admin", "ROLE_ADMIN", true),
                ErrorCode.INVALID_ORDER_STATUS_TRANSITION);

        Order completedOrder = orderWithStatus(23L, 100L, OrderStatus.COMPLETED);
        when(orderRepository.findByIdForUpdate(23L)).thenReturn(Optional.of(completedOrder));
        assertBusinessError(
                () -> orderService.cancelOrder(23L, cancelReq, 100L, "owner", "ROLE_CUSTOMER", false),
                ErrorCode.INVALID_ORDER_STATUS_TRANSITION);

        verifyNoInteractions(productRepository, eventPublisher);
    }

    @Test
    @DisplayName("PCL-ORD-08: Cancels order atomically, restores stock in ascending productId order, and publishes events")
    void cancelOrder_shouldRestoreStockInLockOrderAndPublishStatusAndCacheInvalidationEvents() {
        Order order = orderWithStatus(30L, 100L, OrderStatus.CONFIRMED);
        order.addItem(OrderItem.builder()
                .productId(20L).productNameSnapshot("P20").unitPrice(new BigDecimal("10.00")).quantity(2).build());
        order.addItem(OrderItem.builder()
                .productId(5L).productNameSnapshot("P5").unitPrice(new BigDecimal("20.00")).quantity(1).build());
        order.addItem(OrderItem.builder()
                .productId(20L).productNameSnapshot("P20").unitPrice(new BigDecimal("10.00")).quantity(3).build());

        when(orderRepository.findByIdForUpdate(30L)).thenReturn(Optional.of(order));
        when(orderRepository.saveAndFlush(order)).thenReturn(order);
        OrderResponse expected = sampleOrderResponse(30L, OrderStatus.CANCELLED);
        when(orderMapper.toResponse(order)).thenReturn(expected);
        when(productRepository.adjustStockAtomically(
                eq(5L), eq(1), eq(ProductStatus.ACTIVE), eq(ProductStatus.OUT_OF_STOCK),
                eq(ProductStatus.DISCONTINUED), any(LocalDateTime.class)))
                .thenReturn(1);
        when(productRepository.adjustStockAtomically(
                eq(20L), eq(5), eq(ProductStatus.ACTIVE), eq(ProductStatus.OUT_OF_STOCK),
                eq(ProductStatus.DISCONTINUED), any(LocalDateTime.class)))
                .thenReturn(1);

        // Nhân viên đặc quyền (privilegedActor = true) được phép hủy đơn hộ khách
        OrderResponse result = orderService.cancelOrder(
                30L, new CancelOrderRequest("Customer requested cancellation"), 2L, "staff_01", "ROLE_STAFF", true);

        assertThat(result).isSameAs(expected);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);

        InOrder restoreOrder = inOrder(productRepository);
        restoreOrder.verify(productRepository).adjustStockAtomically(
                eq(5L), eq(1), eq(ProductStatus.ACTIVE), eq(ProductStatus.OUT_OF_STOCK),
                eq(ProductStatus.DISCONTINUED), any(LocalDateTime.class));
        restoreOrder.verify(productRepository).adjustStockAtomically(
                eq(20L), eq(5), eq(ProductStatus.ACTIVE), eq(ProductStatus.OUT_OF_STOCK),
                eq(ProductStatus.DISCONTINUED), any(LocalDateTime.class));

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, times(2)).publishEvent(eventCaptor.capture());
        assertThat(eventCaptor.getAllValues())
                .anySatisfy(e -> {
                    assertThat(e).isInstanceOf(OrderStatusChangedEvent.class);
                    OrderStatusChangedEvent statusEvent = (OrderStatusChangedEvent) e;
                    assertThat(statusEvent.previousStatus()).isEqualTo(OrderStatus.CONFIRMED);
                    assertThat(statusEvent.newStatus()).isEqualTo(OrderStatus.CANCELLED);
                })
                .anySatisfy(e -> {
                    assertThat(e).isInstanceOf(ProductCacheInvalidationEvent.class);
                    assertThat(((ProductCacheInvalidationEvent) e).productIds()).containsExactlyInAnyOrder(5L, 20L);
                });

        // Chủ đơn tự hủy với CancelOrderRequest == null phải vượt qua kiểm tra IDOR và giữ reason == null
        Order ownerOrder = orderWithStatus(31L, 100L, OrderStatus.PENDING);
        ownerOrder.addItem(OrderItem.builder()
                .productId(7L).productNameSnapshot("P7").unitPrice(new BigDecimal("50.00")).quantity(2).build());
        when(orderRepository.findByIdForUpdate(31L)).thenReturn(Optional.of(ownerOrder));
        when(orderRepository.saveAndFlush(ownerOrder)).thenReturn(ownerOrder);
        OrderResponse ownerExpected = sampleOrderResponse(31L, OrderStatus.CANCELLED);
        when(orderMapper.toResponse(ownerOrder)).thenReturn(ownerExpected);
        when(productRepository.adjustStockAtomically(
                eq(7L), eq(2), eq(ProductStatus.ACTIVE), eq(ProductStatus.OUT_OF_STOCK),
                eq(ProductStatus.DISCONTINUED), any(LocalDateTime.class)))
                .thenReturn(1);

        OrderResponse ownerResult = orderService.cancelOrder(
                31L, null, 100L, "owner_100", "ROLE_CUSTOMER", false);
        assertThat(ownerResult).isSameAs(ownerExpected);
        assertThat(ownerOrder.getStatus()).isEqualTo(OrderStatus.CANCELLED);

        ArgumentCaptor<Object> allEventsCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, times(4)).publishEvent(allEventsCaptor.capture());
        assertThat(allEventsCaptor.getAllValues().subList(2, 4))
                .anySatisfy(e -> {
                    assertThat(e).isInstanceOf(OrderStatusChangedEvent.class);
                    OrderStatusChangedEvent statusEvent = (OrderStatusChangedEvent) e;
                    assertThat(statusEvent.orderId()).isEqualTo(31L);
                    assertThat(statusEvent.reason()).isNull();
                })
                .anySatisfy(e -> {
                    assertThat(e).isInstanceOf(ProductCacheInvalidationEvent.class);
                    assertThat(((ProductCacheInvalidationEvent) e).productIds()).containsExactly(7L);
                });
    }

    private static void assertBusinessError(Runnable action, ErrorCode expectedCode) {
        assertThatThrownBy(action::run)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode()).isEqualTo(expectedCode));
    }

    private static Product product(
            Long id,
            String sku,
            String name,
            String price,
            int stock,
            ProductStatus status) {
        return Product.builder()
                .id(id)
                .sku(sku)
                .name(name)
                .category("ELECTRONICS")
                .price(new BigDecimal(price))
                .stock(stock)
                .status(status)
                .build();
    }

    private static Order orderWithStatus(Long id, Long customerId, OrderStatus status) {
        return Order.builder()
                .id(id)
                .orderCode("ORD-20261228-" + id)
                .customerId(customerId)
                .customerName("Customer " + customerId)
                .status(status)
                .totalAmount(new BigDecimal("100.00"))
                .build();
    }

    private static OrderResponse sampleOrderResponse(Long id, OrderStatus status) {
        return new OrderResponse(
                id,
                "ORD-20261228-" + id,
                100L,
                "Customer 100",
                status,
                new BigDecimal("100.00"),
                LocalDateTime.now(),
                LocalDateTime.now(),
                List.of());
    }
}
