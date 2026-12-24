package com.enterprise.portal.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.dto.request.CancelOrderRequest;
import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.OrderItemRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.dto.request.UpdateOrderStatusRequest;
import com.enterprise.portal.dto.response.OrderResponse;
import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.event.OrderPostProcessDispatcher;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.security.JwtAuthenticationFilter;
import com.enterprise.portal.service.impl.OrderServiceImpl;
import com.enterprise.portal.util.TraceIdFilter;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Integration and concurrency tests verifying order state transitions, atomic cancellation stock restoration,
 * anti-double-refund locking, IDOR protection, {@code rollbackFor}, and {@code AFTER_COMMIT} event isolation.
 */
@SpringBootTest
@AutoConfigureMockMvc
class OrderTransactionBoundaryTest {

    private static final String TEST_SKU_PREFIX = "TX-IT-";
    private static final String TEST_USERNAME_PREFIX = "tx_it_";
    private static final long TEST_CUSTOMER_ID_MIN = 910_000L;

    private final OrderService orderService;
    private final ProductRepository productRepository;
    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redisTemplate;
    private final MongoTemplate mongoTemplate;
    private final JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    private OrderPostProcessDispatcher postProcessDispatcher;

    @Autowired
    OrderTransactionBoundaryTest(
            OrderService orderService,
            ProductRepository productRepository,
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            StringRedisTemplate redisTemplate,
            MongoTemplate mongoTemplate,
            JdbcTemplate jdbcTemplate) {
        this.orderService = orderService;
        this.productRepository = productRepository;
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.redisTemplate = redisTemplate;
        this.mongoTemplate = mongoTemplate;
        this.jdbcTemplate = jdbcTemplate;
    }

    @BeforeEach
    void setUp() {
        cleanupTestData();
    }

    @AfterEach
    void tearDown() {
        cleanupTestData();
    }

    @Test
    void updateOrderStatus_shouldEnforceStateMachineAndRejectCancelViaStatusEndpoint() throws Exception {
        Product product = seedProduct("TX-IT-STATE-1", "State Machine Laptop", "1200.00", 5, ProductStatus.ACTIVE);
        String customerToken = registerAndLogin("tx_it_cust_state", "Customer State", false);
        String staffToken = registerAndLogin("tx_it_staff_state", "Staff State", true);

        // Đơn 1: đi hết vòng đời hợp lệ PENDING -> CONFIRMED -> PAID -> SHIPPING -> COMPLETED
        long firstOrderId = placeOrderViaApi(customerToken, product.getId(), 1);
        assertStatusTransitionOk(staffToken, firstOrderId, OrderStatus.CONFIRMED, "Order verified");
        assertStatusTransitionOk(staffToken, firstOrderId, OrderStatus.PAID, "Payment confirmed");
        assertStatusTransitionOk(staffToken, firstOrderId, OrderStatus.SHIPPING, "Handed to courier");
        assertStatusTransitionOk(staffToken, firstOrderId, OrderStatus.COMPLETED, "Delivered to customer");

        // Từ COMPLETED không được chuyển tiếp sang bất kỳ trạng thái nào
        assertStatusTransitionRejected(staffToken, firstOrderId, OrderStatus.CONFIRMED);
        assertStatusTransitionRejected(staffToken, firstOrderId, OrderStatus.CANCELLED);

        // Đơn 2: chặn nhảy cóc, chặn CANCELLED qua /status, và chặn ROLE_CUSTOMER gọi /status
        long secondOrderId = placeOrderViaApi(customerToken, product.getId(), 1);
        assertStatusTransitionRejected(staffToken, secondOrderId, OrderStatus.SHIPPING);
        assertStatusTransitionRejected(staffToken, secondOrderId, OrderStatus.CANCELLED);

        mockMvc.perform(patch("/api/v1/orders/{id}/status", secondOrderId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new UpdateOrderStatusRequest(OrderStatus.CONFIRMED, "Unauthorized try"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
    }

    @Test
    void cancelOrder_shouldRestoreStockAndStatusWithoutResurrectingDiscontinuedProduct() {
        Product productA = seedProduct("TX-IT-RST-A", "Restore Active Product", "250.00", 3, ProductStatus.ACTIVE);
        Product productB = seedProduct("TX-IT-RST-B", "Restore Discontinued Product", "150.00", 2, ProductStatus.ACTIVE);

        OrderResponse placed = orderService.placeOrder(
                new PlaceOrderRequest(List.of(
                        new OrderItemRequest(productA.getId(), 3),
                        new OrderItemRequest(productB.getId(), 1))),
                910_001L,
                "Customer Restore");

        Product productAAfterPlace = productRepository.findById(productA.getId()).orElseThrow();
        Product productBAfterPlace = productRepository.findById(productB.getId()).orElseThrow();
        assertEquals(0, productAAfterPlace.getStock());
        assertEquals(ProductStatus.OUT_OF_STOCK, productAAfterPlace.getStatus());
        assertEquals(1, productBAfterPlace.getStock());
        assertEquals(ProductStatus.ACTIVE, productBAfterPlace.getStatus());

        // Giả lập Admin ngừng kinh doanh sản phẩm B trong lúc đơn còn đang chờ xử lý
        jdbcTemplate.update(
                "UPDATE products SET status = ? WHERE id = ?",
                ProductStatus.DISCONTINUED.name(),
                productB.getId());

        OrderResponse cancelled = orderService.cancelOrder(
                placed.id(),
                new CancelOrderRequest("Customer changed mind"),
                910_001L,
                "tx_it_restore_user",
                Role.ROLE_CUSTOMER,
                false);
        assertEquals(OrderStatus.CANCELLED, cancelled.status());
        assertEquals(2, cancelled.items().size());

        // Sản phẩm A hồi sinh OUT_OF_STOCK -> ACTIVE; sản phẩm B cộng lại tồn kho nhưng vẫn giữ DISCONTINUED
        Product reloadedA = productRepository.findById(productA.getId()).orElseThrow();
        Product reloadedB = productRepository.findById(productB.getId()).orElseThrow();
        assertEquals(3, reloadedA.getStock());
        assertEquals(ProductStatus.ACTIVE, reloadedA.getStatus());
        assertEquals(2, reloadedB.getStock());
        assertEquals(ProductStatus.DISCONTINUED, reloadedB.getStatus());

        BusinessException repeatCancel = assertThrows(
                BusinessException.class,
                () -> orderService.cancelOrder(
                        placed.id(),
                        new CancelOrderRequest("Duplicate cancel"),
                        910_001L,
                        "tx_it_restore_user",
                        Role.ROLE_CUSTOMER,
                        false));
        assertEquals(ErrorCode.INVALID_ORDER_STATUS_TRANSITION, repeatCancel.getErrorCode());
    }

    @Test
    void concurrentDoubleCancel_10ThreadsRacingOnSameOrder_shouldRestoreStockExactlyOnce() throws Exception {
        Product product = seedProduct("TX-IT-DBL-1", "Double Cancel Keyboard", "180.00", 5, ProductStatus.ACTIVE);
        OrderResponse placed = orderService.placeOrder(
                new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 3))),
                910_100L,
                "Concurrent Cancel Customer");
        assertEquals(2, productRepository.findById(product.getId()).orElseThrow().getStock());

        int threadCount = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);
        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger invalidTransitionCount = new AtomicInteger();
        List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

        try {
            for (int i = 0; i < threadCount; i++) {
                final int threadIndex = i;
                pool.execute(() -> {
                    readyLatch.countDown();
                    try {
                        startLatch.await();
                        orderService.cancelOrder(
                                placed.id(),
                                new CancelOrderRequest("Concurrent click #" + threadIndex),
                                910_100L,
                                "tx_it_dbl_" + threadIndex,
                                Role.ROLE_CUSTOMER,
                                false);
                        successCount.incrementAndGet();
                    } catch (BusinessException ex) {
                        if (ex.getErrorCode() == ErrorCode.INVALID_ORDER_STATUS_TRANSITION) {
                            invalidTransitionCount.incrementAndGet();
                        } else {
                            unexpectedErrors.add(ex);
                        }
                    } catch (Throwable ex) {
                        unexpectedErrors.add(ex);
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            assertTrue(readyLatch.await(10, TimeUnit.SECONDS), "Worker threads failed to initialize");
            startLatch.countDown();
            assertTrue(doneLatch.await(30, TimeUnit.SECONDS), "Concurrent cancel tasks timed out");
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        // Khóa FOR UPDATE trên orders.id đảm bảo đúng 1 luồng hủy thành công và kho chỉ hoàn đúng +3 một lần
        assertEquals(1, successCount.get());
        assertEquals(9, invalidTransitionCount.get());
        assertTrue(unexpectedErrors.isEmpty(), () -> "Unexpected errors: " + unexpectedErrors);

        Product reloaded = productRepository.findById(product.getId()).orElseThrow();
        assertEquals(5, reloaded.getStock());
        assertEquals(ProductStatus.ACTIVE, reloaded.getStatus());
    }

    @Test
    void cancelOrderApi_shouldEnforceOwnershipAntiIdorForCustomerAndAllowStaff() throws Exception {
        Product product = seedProduct("TX-IT-IDOR-1", "IDOR Protected Monitor", "450.00", 10, ProductStatus.ACTIVE);
        String customerAToken = registerAndLogin("tx_it_idor_a", "Customer A", false);
        String customerBToken = registerAndLogin("tx_it_idor_b", "Customer B", false);
        String staffToken = registerAndLogin("tx_it_idor_staff", "Staff Actor", true);

        long firstOrderId = placeOrderViaApi(customerAToken, product.getId(), 2);
        assertEquals(8, productRepository.findById(product.getId()).orElseThrow().getStock());

        // Customer B cố hủy đơn của Customer A -> bị chặn 403 FORBIDDEN (chống IDOR) và không hoàn kho
        mockMvc.perform(post("/api/v1/orders/{id}/cancel", firstOrderId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customerBToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CancelOrderRequest("Malicious cancel"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
        assertEquals(8, productRepository.findById(product.getId()).orElseThrow().getStock());

        // Chính chủ Customer A hủy đơn không cần body -> 200 OK và hoàn kho về 10
        mockMvc.perform(post("/api/v1/orders/{id}/cancel", firstOrderId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customerAToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.status").value(OrderStatus.CANCELLED.name()));
        assertEquals(10, productRepository.findById(product.getId()).orElseThrow().getStock());

        // Đơn 2 do Customer A đặt -> Staff có quyền hủy hộ và hoàn kho
        long secondOrderId = placeOrderViaApi(customerAToken, product.getId(), 4);
        assertEquals(6, productRepository.findById(product.getId()).orElseThrow().getStock());

        mockMvc.perform(post("/api/v1/orders/{id}/cancel", secondOrderId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staffToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CancelOrderRequest("Cancelled by staff"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.status").value(OrderStatus.CANCELLED.name()));
        assertEquals(10, productRepository.findById(product.getId()).orElseThrow().getStock());
    }

    @Test
    void transactionalEventListener_shouldFireOnlyAfterCommitAndNeverOnRollback() {
        reset(postProcessDispatcher);
        Product productA = seedProduct("TX-IT-EVT-A", "Event Available Item", "99.00", 5, ProductStatus.ACTIVE);
        Product productB = seedProduct("TX-IT-EVT-B", "Event Empty Item", "59.00", 0, ProductStatus.OUT_OF_STOCK);

        // Giao dịch thất bại ở món thứ 2 -> rollback toàn bộ và tuyệt đối không kích hoạt AFTER_COMMIT listener
        BusinessException ex = assertThrows(
                BusinessException.class,
                () -> orderService.placeOrder(
                        new PlaceOrderRequest(List.of(
                                new OrderItemRequest(productA.getId(), 1),
                                new OrderItemRequest(productB.getId(), 1))),
                        910_200L,
                        "Rollback Customer"));
        assertEquals(ErrorCode.INSUFFICIENT_STOCK, ex.getErrorCode());
        assertEquals(5, productRepository.findById(productA.getId()).orElseThrow().getStock());
        verify(postProcessDispatcher, never()).dispatchOrderCreated(any());

        String previousTraceId = MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY);
        MDC.put(TraceIdFilter.TRACE_ID_MDC_KEY, "trace-tx-commit");
        try {
            OrderResponse created = orderService.placeOrder(
                    new PlaceOrderRequest(List.of(new OrderItemRequest(productA.getId(), 1))),
                    910_200L,
                    "Commit Customer");

            verify(postProcessDispatcher, times(1)).dispatchOrderCreated(argThat(event ->
                    event.orderId().equals(created.id())
                            && event.orderCode().equals(created.orderCode())
                            && "trace-tx-commit".equals(event.traceId())));

            // Chuyển trạng thái hợp lệ (PENDING -> CONFIRMED) commit thành công -> bắn đúng 1 event
            orderService.updateOrderStatus(
                    created.id(),
                    new UpdateOrderStatusRequest(OrderStatus.CONFIRMED, "Verified by staff"),
                    "tx_it_evt_staff",
                    Role.ROLE_STAFF);

            verify(postProcessDispatcher, times(1)).dispatchOrderStatusChanged(argThat(event ->
                    event.orderId().equals(created.id())
                            && event.previousStatus() == OrderStatus.PENDING
                            && event.newStatus() == OrderStatus.CONFIRMED
                            && "Verified by staff".equals(event.reason())
                            && "trace-tx-commit".equals(event.traceId())));

            // Chuyển trạng thái lỗi (CONFIRMED -> SHIPPING) rollback -> tuyệt đối không bắn thêm event
            BusinessException invalidStatusEx = assertThrows(
                    BusinessException.class,
                    () -> orderService.updateOrderStatus(
                            created.id(),
                            new UpdateOrderStatusRequest(OrderStatus.SHIPPING, "Skip PAID step"),
                            "tx_it_evt_staff",
                            Role.ROLE_STAFF));
            assertEquals(ErrorCode.INVALID_ORDER_STATUS_TRANSITION, invalidStatusEx.getErrorCode());
            verify(postProcessDispatcher, times(1)).dispatchOrderStatusChanged(any());

            orderService.cancelOrder(
                    created.id(),
                    new CancelOrderRequest("Cancel after commit"),
                    910_200L,
                    "tx_it_evt_user",
                    Role.ROLE_CUSTOMER,
                    false);

            verify(postProcessDispatcher, times(1)).dispatchOrderStatusChanged(argThat(event ->
                    event.orderId().equals(created.id())
                            && event.previousStatus() == OrderStatus.CONFIRMED
                            && event.newStatus() == OrderStatus.CANCELLED
                            && "Cancel after commit".equals(event.reason())
                            && "trace-tx-commit".equals(event.traceId())));
            verify(postProcessDispatcher, times(2)).dispatchOrderStatusChanged(any());
        } finally {
            if (previousTraceId != null) {
                MDC.put(TraceIdFilter.TRACE_ID_MDC_KEY, previousTraceId);
            } else {
                MDC.remove(TraceIdFilter.TRACE_ID_MDC_KEY);
            }
        }
    }

    @Test
    void transactionalAnnotations_shouldDeclareExplicitRollbackForException() throws NoSuchMethodException {
        Method updateMethod = OrderServiceImpl.class.getMethod(
                "updateOrderStatus",
                Long.class,
                UpdateOrderStatusRequest.class,
                String.class,
                String.class);
        Method cancelMethod = OrderServiceImpl.class.getMethod(
                "cancelOrder",
                Long.class,
                CancelOrderRequest.class,
                Long.class,
                String.class,
                String.class,
                boolean.class);

        Transactional updateTx = updateMethod.getAnnotation(Transactional.class);
        Transactional cancelTx = cancelMethod.getAnnotation(Transactional.class);

        assertNotNull(updateTx, "updateOrderStatus must declare @Transactional");
        assertNotNull(cancelTx, "cancelOrder must declare @Transactional");
        assertTrue(
                Arrays.asList(updateTx.rollbackFor()).contains(Exception.class),
                "updateOrderStatus must declare rollbackFor = Exception.class");
        assertTrue(
                Arrays.asList(cancelTx.rollbackFor()).contains(Exception.class),
                "cancelOrder must declare rollbackFor = Exception.class");
    }

    private Product seedProduct(String sku, String name, String price, int stock, ProductStatus status) {
        Product product = Product.builder()
                .sku(sku)
                .name(name)
                .category("Electronics")
                .price(new BigDecimal(price))
                .stock(stock)
                .status(status)
                .build();
        return productRepository.saveAndFlush(product);
    }

    private String registerAndLogin(String username, String fullName, boolean promoteToStaff) throws Exception {
        RegisterRequest registerRequest = new RegisterRequest(username, "TxPass@123", fullName);
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(registerRequest)))
                .andExpect(status().isCreated());

        if (promoteToStaff) {
            jdbcTemplate.update(
                    """
                    INSERT INTO user_roles (user_id, role_id)
                    SELECT u.id, r.id
                      FROM users u
                      JOIN roles r ON r.code = ?
                     WHERE u.username = ?
                    """,
                    Role.ROLE_STAFF,
                    username);
        }

        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(username, "TxPass@123"))))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode loginJson = objectMapper.readTree(loginResult.getResponse().getContentAsString());
        return loginJson.path("data").path("accessToken").asString();
    }

    private long placeOrderViaApi(String accessToken, Long productId, int quantity) throws Exception {
        PlaceOrderRequest request = new PlaceOrderRequest(List.of(new OrderItemRequest(productId, quantity)));
        MvcResult result = mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + accessToken)
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, "tx-api-idem-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value(OrderStatus.PENDING.name()))
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        return body.path("data").path("id").asLong();
    }

    private void assertStatusTransitionOk(
            String staffToken,
            long orderId,
            OrderStatus targetStatus,
            String reason) throws Exception {
        mockMvc.perform(patch("/api/v1/orders/{id}/status", orderId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staffToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new UpdateOrderStatusRequest(targetStatus, reason))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.status").value(targetStatus.name()));
    }

    private void assertStatusTransitionRejected(
            String staffToken,
            long orderId,
            OrderStatus targetStatus) throws Exception {
        mockMvc.perform(patch("/api/v1/orders/{id}/status", orderId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staffToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new UpdateOrderStatusRequest(targetStatus, "Invalid transition check"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_ORDER_STATUS_TRANSITION.getCode()));
    }

    private void cleanupTestData() {
        List<Long> userIds = jdbcTemplate.queryForList(
                "SELECT id FROM users WHERE username LIKE ?",
                Long.class,
                TEST_USERNAME_PREFIX + "%");
        for (Long userId : userIds) {
            List<Long> orderIds = jdbcTemplate.queryForList(
                    "SELECT id FROM orders WHERE customer_id = ?",
                    Long.class,
                    userId);
            if (!orderIds.isEmpty()) {
                mongoTemplate.remove(Query.query(Criteria.where("orderId").in(orderIds)), OrderAuditLog.class);
            }
            jdbcTemplate.update("DELETE FROM orders WHERE customer_id = ?", userId);
            redisTemplate.delete("portal:auth:revoked-before:" + userId);
            Set<String> refreshKeys = redisTemplate.keys("portal:auth:refresh:" + userId + ":*");
            if (refreshKeys != null && !refreshKeys.isEmpty()) {
                redisTemplate.delete(refreshKeys);
            }
            Set<String> idempotencyKeys = redisTemplate.keys("portal:order:idempotency:" + userId + ":*");
            if (idempotencyKeys != null && !idempotencyKeys.isEmpty()) {
                redisTemplate.delete(idempotencyKeys);
            }
        }
        List<Long> syntheticOrderIds = jdbcTemplate.queryForList(
                "SELECT id FROM orders WHERE customer_id >= ?",
                Long.class,
                TEST_CUSTOMER_ID_MIN);
        if (!syntheticOrderIds.isEmpty()) {
            mongoTemplate.remove(Query.query(Criteria.where("orderId").in(syntheticOrderIds)), OrderAuditLog.class);
        }
        jdbcTemplate.update("DELETE FROM orders WHERE customer_id >= ?", TEST_CUSTOMER_ID_MIN);
        jdbcTemplate.update(
                "DELETE ur FROM user_roles ur JOIN users u ON ur.user_id = u.id WHERE u.username LIKE ?",
                TEST_USERNAME_PREFIX + "%");
        jdbcTemplate.update(
                "DELETE FROM users WHERE username LIKE ?",
                TEST_USERNAME_PREFIX + "%");
        jdbcTemplate.update(
                "DELETE FROM products WHERE sku LIKE ?",
                TEST_SKU_PREFIX + "%");
    }
}
