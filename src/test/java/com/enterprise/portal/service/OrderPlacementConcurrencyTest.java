package com.enterprise.portal.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.OrderItemRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.dto.response.OrderResponse;
import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.OrderRepository;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.security.JwtAuthenticationFilter;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Concurrency and integration tests on live MySQL 8.0 verifying zero overselling and deadlock freedom
 * across Atomic Conditional Update, Pessimistic Locking, and Optimistic Locking strategies.
 */
@SpringBootTest
@AutoConfigureMockMvc
class OrderPlacementConcurrencyTest {

    private static final String TEST_SKU_PREFIX = "CONC-IT-";
    private static final String TEST_USERNAME_PREFIX = "ord_it_";
    private static final long TEST_CUSTOMER_ID_MIN = 900_000L;

    private final OrderService orderService;
    private final ProductRepository productRepository;
    private final OrderRepository orderRepository;
    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redisTemplate;
    private final MongoTemplate mongoTemplate;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    OrderPlacementConcurrencyTest(
            OrderService orderService,
            ProductRepository productRepository,
            OrderRepository orderRepository,
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            StringRedisTemplate redisTemplate,
            MongoTemplate mongoTemplate,
            JdbcTemplate jdbcTemplate) {
        this.orderService = orderService;
        this.productRepository = productRepository;
        this.orderRepository = orderRepository;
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
    void atomicConditionalUpdate_30ConcurrentBuyersForStock5_shouldNeverOversell() throws Exception {
        Product product = seedProduct("CONC-IT-ATOM-1", "Atomic Laptop", "1000.00", 5, ProductStatus.ACTIVE);

        ConcurrencyOutcome outcome = runConcurrentBuyers(
                30,
                901_000L,
                index -> new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 1))),
                StockDeductionStrategy.ATOMIC_CONDITIONAL_UPDATE);

        // Đúng 5 đơn thành công, đúng 25 đơn thiếu hàng, 0 lỗi bất ngờ -> tuyệt đối không oversell
        assertEquals(5, outcome.successCount());
        assertEquals(25, outcome.insufficientStockCount());
        assertEquals(0, outcome.concurrentConflictCount());
        assertTrue(outcome.unexpectedErrors().isEmpty(), () -> "Unexpected errors: " + outcome.unexpectedErrors());

        Product reloaded = productRepository.findById(product.getId()).orElseThrow();
        assertEquals(0, reloaded.getStock());
        assertEquals(ProductStatus.OUT_OF_STOCK, reloaded.getStatus());
        assertEquals(5L, countOrdersInCustomerRange(901_000L, 901_099L));
    }

    @Test
    void pessimisticLock_30ConcurrentBuyersForStock5_shouldNeverOversell() throws Exception {
        Product product = seedProduct("CONC-IT-PESS-1", "Pessimistic Monitor", "500.00", 5, ProductStatus.ACTIVE);

        ConcurrencyOutcome outcome = runConcurrentBuyers(
                30,
                902_000L,
                index -> new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 1))),
                StockDeductionStrategy.PESSIMISTIC_LOCK);

        assertEquals(5, outcome.successCount());
        assertEquals(25, outcome.insufficientStockCount());
        assertEquals(0, outcome.concurrentConflictCount());
        assertTrue(outcome.unexpectedErrors().isEmpty(), () -> "Unexpected errors: " + outcome.unexpectedErrors());

        Product reloaded = productRepository.findById(product.getId()).orElseThrow();
        assertEquals(0, reloaded.getStock());
        assertEquals(ProductStatus.OUT_OF_STOCK, reloaded.getStatus());
        assertEquals(5L, countOrdersInCustomerRange(902_000L, 902_099L));
    }

    @Test
    void multiProductConcurrentOrders_oppositeOrderABvsBA_shouldPreventDeadlockAndRollbackAtomically()
            throws Exception {
        Product productA = seedProduct("CONC-IT-DL-A", "Product A", "100.00", 20, ProductStatus.ACTIVE);
        Product productB = seedProduct("CONC-IT-DL-B", "Product B", "200.00", 6, ProductStatus.ACTIVE);

        // Luồng chẵn gửi [A, B], luồng lẻ gửi [B, A] -> Lock Ordering theo productId tăng dần chống Deadlock 100%
        ConcurrencyOutcome outcome = runConcurrentBuyers(
                20,
                903_000L,
                index -> index % 2 == 0
                        ? new PlaceOrderRequest(List.of(
                                new OrderItemRequest(productA.getId(), 1),
                                new OrderItemRequest(productB.getId(), 1)))
                        : new PlaceOrderRequest(List.of(
                                new OrderItemRequest(productB.getId(), 1),
                                new OrderItemRequest(productA.getId(), 1))),
                StockDeductionStrategy.PESSIMISTIC_LOCK);

        assertEquals(6, outcome.successCount());
        assertEquals(14, outcome.insufficientStockCount());
        assertEquals(0, outcome.concurrentConflictCount());
        assertTrue(outcome.unexpectedErrors().isEmpty(), () -> "Unexpected errors: " + outcome.unexpectedErrors());

        // Rollback toàn bộ transaction: đơn thất bại ở B không làm trừ hụt kho của A (A còn đúng 20 - 6 = 14)
        Product reloadedA = productRepository.findById(productA.getId()).orElseThrow();
        Product reloadedB = productRepository.findById(productB.getId()).orElseThrow();
        assertEquals(14, reloadedA.getStock());
        assertEquals(ProductStatus.ACTIVE, reloadedA.getStatus());
        assertEquals(0, reloadedB.getStock());
        assertEquals(ProductStatus.OUT_OF_STOCK, reloadedB.getStatus());
        assertEquals(6L, countOrdersInCustomerRange(903_000L, 903_099L));

        // Kiểm chứng rollback toàn bộ giao dịch đa sản phẩm trên chiến lược mặc định ATOMIC_CONDITIONAL_UPDATE:
        // Đơn mua [A (còn 14), B (đã hết 0)] thất bại ở B -> kho A vẫn giữ nguyên 14, không bị trừ hụt
        PlaceOrderRequest atomicRollbackReq = new PlaceOrderRequest(List.of(
                new OrderItemRequest(productA.getId(), 2),
                new OrderItemRequest(productB.getId(), 1)));
        BusinessException atomicRollbackEx = assertThrows(
                BusinessException.class,
                () -> orderService.placeOrder(
                        atomicRollbackReq, 903_999L, "Atomic Rollback Buyer", StockDeductionStrategy.ATOMIC_CONDITIONAL_UPDATE));
        assertEquals(ErrorCode.INSUFFICIENT_STOCK, atomicRollbackEx.getErrorCode());
        assertEquals(14, productRepository.findById(productA.getId()).orElseThrow().getStock());
    }

    @Test
    void optimisticLock_concurrentBuyersWithBoundedRetry_shouldNeverOversell() throws Exception {
        Product product = seedProduct("CONC-IT-OPT-1", "Optimistic Keyboard", "120.00", 5, ProductStatus.ACTIVE);

        ConcurrencyOutcome outcome = runConcurrentBuyers(
                16,
                904_000L,
                index -> new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 1))),
                StockDeductionStrategy.OPTIMISTIC_LOCK);

        // Không có lỗi 500 hay raw ObjectOptimisticLockingFailureException lọt ra ngoài
        assertTrue(outcome.unexpectedErrors().isEmpty(), () -> "Unexpected errors: " + outcome.unexpectedErrors());
        assertEquals(16, outcome.successCount() + outcome.insufficientStockCount() + outcome.concurrentConflictCount());
        assertTrue(outcome.successCount() >= 1 && outcome.successCount() <= 5);

        // Bất biến bảo toàn tồn kho tuyệt đối: finalStock + successCount == initialStock (5)
        Product reloaded = productRepository.findById(product.getId()).orElseThrow();
        assertTrue(reloaded.getStock() >= 0);
        assertEquals(5, reloaded.getStock() + outcome.successCount());
        assertEquals((long) outcome.successCount(), reloaded.getVersion());
        assertEquals(outcome.successCount(), countOrdersInCustomerRange(904_000L, 904_099L));
    }

    @Test
    void placeOrder_shouldMergeDuplicateItemsResolveServerPriceAndRejectDiscontinuedOrMissing() {
        Product activeProduct = seedProduct("CONC-IT-BIZ-1", "USB Hub", "150.00", 10, ProductStatus.ACTIVE);
        Product discontinuedProduct = seedProduct(
                "CONC-IT-BIZ-2", "Legacy Mouse", "50.00", 10, ProductStatus.DISCONTINUED);

        // 1. Gửi trùng productId trong cùng đơn -> gộp thành 1 dòng qty=5, tính tiền theo giá DB (750.00)
        PlaceOrderRequest duplicateItemsRequest = new PlaceOrderRequest(List.of(
                new OrderItemRequest(activeProduct.getId(), 2),
                new OrderItemRequest(activeProduct.getId(), 3)));
        OrderResponse response = orderService.placeOrder(duplicateItemsRequest, 905_001L, "Alice Buyer");

        assertTrue(response.orderCode().startsWith("ORD-"));
        assertEquals(OrderStatus.PENDING, response.status());
        assertEquals(1, response.items().size());
        assertEquals(5, response.items().get(0).quantity());
        assertEquals(0, new BigDecimal("150.00").compareTo(response.items().get(0).unitPrice()));
        assertEquals(0, new BigDecimal("750.00").compareTo(response.items().get(0).subtotal()));
        assertEquals(0, new BigDecimal("750.00").compareTo(response.totalAmount()));
        assertEquals(5, productRepository.findById(activeProduct.getId()).orElseThrow().getStock());

        // 2. Đặt hàng sản phẩm DISCONTINUED -> 409 PRODUCT_NOT_AVAILABLE
        PlaceOrderRequest discontinuedRequest = new PlaceOrderRequest(
                List.of(new OrderItemRequest(discontinuedProduct.getId(), 1)));
        BusinessException discontinuedEx = assertThrows(
                BusinessException.class,
                () -> orderService.placeOrder(discontinuedRequest, 905_002L, "Bob Buyer"));
        assertEquals(ErrorCode.PRODUCT_NOT_AVAILABLE, discontinuedEx.getErrorCode());

        // 3. Đặt hàng productId không tồn tại -> 404 PRODUCT_NOT_FOUND
        PlaceOrderRequest missingRequest = new PlaceOrderRequest(List.of(new OrderItemRequest(999_999L, 1)));
        BusinessException missingEx = assertThrows(
                BusinessException.class,
                () -> orderService.placeOrder(missingRequest, 905_003L, "Charlie Buyer"));
        assertEquals(ErrorCode.PRODUCT_NOT_FOUND, missingEx.getErrorCode());
    }

    @Test
    void postOrdersApi_shouldAllowAuthenticatedCustomerAndEnforceSecurity() throws Exception {
        Product product = seedProduct("CONC-IT-API-1", "API Headphones", "200.00", 3, ProductStatus.ACTIVE);
        PlaceOrderRequest orderRequest = new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 2)));

        // 1. Chưa đăng nhập -> 401 UNAUTHORIZED
        mockMvc.perform(post("/api/v1/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(orderRequest)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

        // 2. ROLE_CUSTOMER đăng ký + đăng nhập -> đặt hàng thành công (201 Created), tính tiền từ DB (400.00)
        String accessToken = registerAndLoginCustomer("ord_it_buyer", "BuyerPass123!", "Buyer User");
        mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + accessToken)
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, "conc-api-idem-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(orderRequest)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.orderCode").isNotEmpty())
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.totalAmount").value(400.00));

        assertEquals(1, productRepository.findById(product.getId()).orElseThrow().getStock());
        assertTrue(orderRepository.count() >= 1L);

        // 3. ROLE_CUSTOMER gọi GET /api/v1/orders vẫn bị chặn 403 FORBIDDEN theo đúng quy tắc RBAC
        mockMvc.perform(get("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + accessToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
    }

    private ConcurrencyOutcome runConcurrentBuyers(
            int threadCount,
            long baseCustomerId,
            IntFunction<PlaceOrderRequest> requestFactory,
            StockDeductionStrategy strategy) throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);

        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger insufficientStockCount = new AtomicInteger();
        AtomicInteger concurrentConflictCount = new AtomicInteger();
        List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

        try {
            for (int i = 0; i < threadCount; i++) {
                final int index = i;
                executor.execute(() -> {
                    readyLatch.countDown();
                    try {
                        startLatch.await();
                        orderService.placeOrder(
                                requestFactory.apply(index),
                                baseCustomerId + index,
                                "Concurrent Buyer " + index,
                                strategy);
                        successCount.incrementAndGet();
                    } catch (BusinessException ex) {
                        if (ex.getErrorCode() == ErrorCode.INSUFFICIENT_STOCK) {
                            insufficientStockCount.incrementAndGet();
                        } else if (ex.getErrorCode() == ErrorCode.CONCURRENT_MODIFICATION) {
                            concurrentConflictCount.incrementAndGet();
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

            assertTrue(readyLatch.await(10, TimeUnit.SECONDS), "Worker threads failed to become ready");
            startLatch.countDown();
            assertTrue(doneLatch.await(30, TimeUnit.SECONDS), "Concurrent order placement timed out");
        } finally {
            executor.shutdownNow();
        }

        return new ConcurrencyOutcome(
                successCount.get(),
                insufficientStockCount.get(),
                concurrentConflictCount.get(),
                List.copyOf(unexpectedErrors));
    }

    private Product seedProduct(String sku, String name, String price, int stock, ProductStatus status) {
        return productRepository.saveAndFlush(Product.builder()
                .sku(sku)
                .name(name)
                .category("CONCURRENCY_TEST")
                .price(new BigDecimal(price))
                .stock(stock)
                .status(status)
                .build());
    }

    private long countOrdersInCustomerRange(long minCustomerId, long maxCustomerId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE customer_id BETWEEN ? AND ?",
                Long.class,
                minCustomerId,
                maxCustomerId);
        return count != null ? count : 0L;
    }

    private String registerAndLoginCustomer(String username, String password, String fullName) throws Exception {
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new RegisterRequest(username, password, fullName))))
                .andExpect(status().isCreated());

        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(username, password))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(loginResult.getResponse().getContentAsString()).path("data");
        return data.path("accessToken").asString();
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

    private record ConcurrencyOutcome(
            int successCount,
            int insufficientStockCount,
            int concurrentConflictCount,
            List<Throwable> unexpectedErrors) {
    }
}
