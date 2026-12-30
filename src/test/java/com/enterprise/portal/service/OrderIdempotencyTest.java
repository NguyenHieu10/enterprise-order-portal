package com.enterprise.portal.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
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
import com.enterprise.portal.util.RedisKeys;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
 * Integration and concurrency tests verifying Redis {@code SET NX EX} idempotency protection,
 * payload fingerprint conflict detection, failure lock release, and cross-user isolation on {@code POST /api/v1/orders}.
 */
@SpringBootTest
@AutoConfigureMockMvc
class OrderIdempotencyTest {

    private static final String TEST_SKU_PREFIX = "IDEM-IT-";
    private static final String TEST_USERNAME_PREFIX = "idem_it_";
    private static final long TEST_CUSTOMER_ID_MIN = 920_000L;

    private final OrderIdempotencyService orderIdempotencyService;
    private final OrderIdempotencyStore orderIdempotencyStore;
    private final ProductRepository productRepository;
    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redisTemplate;
    private final MongoTemplate mongoTemplate;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    OrderIdempotencyTest(
            OrderIdempotencyService orderIdempotencyService,
            OrderIdempotencyStore orderIdempotencyStore,
            ProductRepository productRepository,
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            StringRedisTemplate redisTemplate,
            MongoTemplate mongoTemplate,
            JdbcTemplate jdbcTemplate) {
        this.orderIdempotencyService = orderIdempotencyService;
        this.orderIdempotencyStore = orderIdempotencyStore;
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
    void postOrders_missingOrInvalidIdempotencyKey_shouldReturn400ValidationError() throws Exception {
        Product product = seedProduct("IDEM-IT-VAL-1", "Validated Mouse", "50.00", 10, ProductStatus.ACTIVE);
        AuthenticatedCustomer customer = registerAndLoginCustomer("idem_it_val", "IdemPass@123", "Validation Customer");
        String requestBody = objectMapper.writeValueAsString(
                new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 2))));

        // Thiếu hoàn toàn header Idempotency-Key -> 400 VALIDATION_ERROR
        mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.VALIDATION_ERROR.getCode()));

        // Header quá ngắn, quá dài (> 64), chứa khoảng trắng hoặc ký tự đặc biệt đều phải bị chặn Fail-Fast
        for (String invalidKey : List.of("short", "a".repeat(65), "idem key 12345", "idem$key#12345")) {
            mockMvc.perform(post("/api/v1/orders")
                            .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                            .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, invalidKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(requestBody))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(ErrorCode.VALIDATION_ERROR.getCode()));
        }

        assertEquals(10, productRepository.findById(product.getId()).orElseThrow().getStock());
        assertEquals(0L, countOrdersForCustomer(customer.userId()));
    }

    @Test
    void postOrders_sameKeyAndSamePayloadEvenReordered_shouldReplayOriginalOrderWithoutDoubleDeduction()
            throws Exception {
        Product productA = seedProduct("IDEM-IT-REP-A", "Replay Keyboard", "100.00", 10, ProductStatus.ACTIVE);
        Product productB = seedProduct("IDEM-IT-REP-B", "Replay Headset", "200.00", 10, ProductStatus.ACTIVE);
        AuthenticatedCustomer customer = registerAndLoginCustomer("idem_it_rep", "IdemPass@123", "Replay Customer");
        String key = "idem-replay-0001";

        PlaceOrderRequest firstPayload = new PlaceOrderRequest(List.of(
                new OrderItemRequest(productA.getId(), 2),
                new OrderItemRequest(productB.getId(), 1)));
        MvcResult firstResult = mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(firstPayload)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value(OrderStatus.PENDING.name()))
                .andReturn();
        JsonNode firstData = objectMapper.readTree(firstResult.getResponse().getContentAsString()).path("data");

        // Gửi lại cùng key nhưng đảo thứ tự [B:1, A:2] -> vẫn khớp dấu vân tay chuẩn hóa và replay đúng đơn cũ
        PlaceOrderRequest reorderedPayload = new PlaceOrderRequest(List.of(
                new OrderItemRequest(productB.getId(), 1),
                new OrderItemRequest(productA.getId(), 2)));
        MvcResult replayResult = mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(reorderedPayload)))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode replayData = objectMapper.readTree(replayResult.getResponse().getContentAsString()).path("data");

        assertEquals(firstData.path("id").asLong(), replayData.path("id").asLong());
        assertEquals(firstData.path("orderCode").asString(), replayData.path("orderCode").asString());
        assertEquals(
                0,
                firstData.path("totalAmount").decimalValue().compareTo(replayData.path("totalAmount").decimalValue()));

        // Gửi lại cùng key với dòng sản phẩm tách rời [A:1, A:1, B:1] -> chuẩn hóa thành [A:2, B:1] vẫn replay đúng đơn cũ
        PlaceOrderRequest splitDuplicateLinePayload = new PlaceOrderRequest(List.of(
                new OrderItemRequest(productA.getId(), 1),
                new OrderItemRequest(productA.getId(), 1),
                new OrderItemRequest(productB.getId(), 1)));
        MvcResult mergedReplayResult = mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(splitDuplicateLinePayload)))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode mergedReplayData = objectMapper.readTree(mergedReplayResult.getResponse().getContentAsString())
                .path("data");
        assertEquals(firstData.path("id").asLong(), mergedReplayData.path("id").asLong());
        assertEquals(firstData.path("orderCode").asString(), mergedReplayData.path("orderCode").asString());

        assertEquals(8, productRepository.findById(productA.getId()).orElseThrow().getStock());
        assertEquals(9, productRepository.findById(productB.getId()).orElseThrow().getStock());
        assertEquals(1L, countOrdersForCustomer(customer.userId()));

        String redisKey = RedisKeys.orderIdempotencyKey(customer.userId() + ":" + key);
        Long ttlSeconds = redisTemplate.getExpire(redisKey, TimeUnit.SECONDS);
        assertNotNull(ttlSeconds);
        assertTrue(ttlSeconds > 0 && ttlSeconds <= RedisKeys.ORDER_IDEMPOTENCY_TTL.getSeconds());
    }

    @Test
    void postOrders_sameKeyWithDifferentPayload_shouldReturn409DuplicateIdempotencyKey() throws Exception {
        Product productA = seedProduct("IDEM-IT-CNF-A", "Conflict Laptop", "1000.00", 10, ProductStatus.ACTIVE);
        Product productB = seedProduct("IDEM-IT-CNF-B", "Conflict Monitor", "400.00", 10, ProductStatus.ACTIVE);
        AuthenticatedCustomer customer = registerAndLoginCustomer("idem_it_cnf", "IdemPass@123", "Conflict Customer");
        String key = "idem-conflict-001";

        mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new PlaceOrderRequest(List.of(new OrderItemRequest(productA.getId(), 1))))))
                .andExpect(status().isCreated());

        // Tái sử dụng cùng key nhưng đổi số lượng -> 409 DUPLICATE_IDEMPOTENCY_KEY
        mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new PlaceOrderRequest(List.of(new OrderItemRequest(productA.getId(), 2))))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.DUPLICATE_IDEMPOTENCY_KEY.getCode()));

        // Tái sử dụng cùng key nhưng đổi sang sản phẩm khác -> 409 DUPLICATE_IDEMPOTENCY_KEY
        mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new PlaceOrderRequest(List.of(new OrderItemRequest(productB.getId(), 1))))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.DUPLICATE_IDEMPOTENCY_KEY.getCode()));

        assertEquals(9, productRepository.findById(productA.getId()).orElseThrow().getStock());
        assertEquals(10, productRepository.findById(productB.getId()).orElseThrow().getStock());
        assertEquals(1L, countOrdersForCustomer(customer.userId()));
    }

    @Test
    void postOrders_10ConcurrentDoubleClicksSameKey_shouldCreateExactlyOneOrderAndDeductStockOnce()
            throws Exception {
        Product product = seedProduct("IDEM-IT-RACE-1", "Double Click Webcam", "150.00", 10, ProductStatus.ACTIVE);
        PlaceOrderRequest request = new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 2)));

        int threadCount = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);

        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger duplicateConflictCount = new AtomicInteger();
        Set<Long> returnedOrderIds = ConcurrentHashMap.newKeySet();
        Set<String> returnedOrderCodes = ConcurrentHashMap.newKeySet();
        List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

        try {
            for (int i = 0; i < threadCount; i++) {
                pool.execute(() -> {
                    readyLatch.countDown();
                    try {
                        startLatch.await();
                        OrderResponse response = orderIdempotencyService.placeOrderIdempotently(
                                "idem-race-0001",
                                request,
                                920_001L,
                                "Double Clicker");
                        returnedOrderIds.add(response.id());
                        returnedOrderCodes.add(response.orderCode());
                        successCount.incrementAndGet();
                    } catch (BusinessException ex) {
                        if (ex.getErrorCode() == ErrorCode.DUPLICATE_IDEMPOTENCY_KEY) {
                            duplicateConflictCount.incrementAndGet();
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
            assertTrue(doneLatch.await(30, TimeUnit.SECONDS), "Concurrent idempotency test timed out");
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        // Luồng thắng SET NX EX tạo đúng 1 đơn; luồng khác hoặc nhận 409 IN_PROGRESS hoặc replay đúng đơn duy nhất đó
        assertTrue(successCount.get() >= 1);
        assertEquals(threadCount, successCount.get() + duplicateConflictCount.get());
        assertEquals(1, returnedOrderIds.size());
        assertEquals(1, returnedOrderCodes.size());
        assertTrue(unexpectedErrors.isEmpty(), () -> "Unexpected errors: " + unexpectedErrors);

        assertEquals(1L, countOrdersForCustomer(920_001L));
        assertEquals(8, productRepository.findById(product.getId()).orElseThrow().getStock());
    }

    @Test
    void postOrders_failedOrderShouldReleaseLockAndAllowRetryWithSameKey() throws Exception {
        Product product = seedProduct("IDEM-IT-RTY-1", "Retry Speaker", "80.00", 1, ProductStatus.ACTIVE);
        AuthenticatedCustomer customer = registerAndLoginCustomer("idem_it_rty", "IdemPass@123", "Retry Customer");
        String key = "idem-retry-0001";

        // Lần 1 thất bại vì thiếu kho (mua 5 trong khi kho chỉ còn 1) -> phải release khóa Redis ngay
        mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 5))))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.INSUFFICIENT_STOCK.getCode()));

        String redisKey = RedisKeys.orderIdempotencyKey(customer.userId() + ":" + key);
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(redisKey)), "Failed order must release Redis lock");

        // Thử lại với đúng key đó (mua 1 sản phẩm hợp lệ) -> 201 Created thành công
        mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 1))))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value(OrderStatus.PENDING.name()));

        assertEquals(0, productRepository.findById(product.getId()).orElseThrow().getStock());
        assertEquals(1L, countOrdersForCustomer(customer.userId()));
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(redisKey)));
    }

    @Test
    void postOrders_sameKeyAcrossTwoDifferentCustomers_shouldStayIsolated() throws Exception {
        Product product = seedProduct("IDEM-IT-ISO-1", "Isolated SSD", "120.00", 10, ProductStatus.ACTIVE);
        AuthenticatedCustomer customerA = registerAndLoginCustomer("idem_it_iso_a", "IdemPass@123", "Customer A");
        AuthenticatedCustomer customerB = registerAndLoginCustomer("idem_it_iso_b", "IdemPass@123", "Customer B");
        String sharedKey = "idem-shared-key-01";

        MvcResult resultA = mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customerA.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, sharedKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 1))))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode orderA = objectMapper.readTree(resultA.getResponse().getContentAsString()).path("data");

        MvcResult resultB = mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customerB.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, sharedKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 2))))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode orderB = objectMapper.readTree(resultB.getResponse().getContentAsString()).path("data");

        assertNotEquals(orderA.path("id").asLong(), orderB.path("id").asLong());
        assertNotEquals(orderA.path("orderCode").asString(), orderB.path("orderCode").asString());
        assertEquals(customerA.userId(), orderA.path("customerId").asLong());
        assertEquals(customerB.userId(), orderB.path("customerId").asLong());
        assertEquals(7, productRepository.findById(product.getId()).orElseThrow().getStock());
    }

    @Test
    void resilienceAndStoreGuards_shouldDegradeGracefullyOnRedisFailuresAndRejectSubMillisecondTtl() {
        OrderIdempotencyStore mockStore = mock(OrderIdempotencyStore.class);
        OrderService mockOrderService = mock(OrderService.class);
        OrderRepository mockOrderRepository = mock(OrderRepository.class);
        OrderMapper mockOrderMapper = mock(OrderMapper.class);
        OrderIdempotencyService isolatedService = new OrderIdempotencyService(
                mockStore, mockOrderService, mockOrderRepository, mockOrderMapper);

        PlaceOrderRequest request = new PlaceOrderRequest(List.of(new OrderItemRequest(10L, 1)));
        OrderResponse committedOrder = new OrderResponse(
                777L,
                "ORD-20261223-DEGRADED",
                920_500L,
                "Resilience Customer",
                OrderStatus.PENDING,
                new BigDecimal("100.00"),
                LocalDateTime.now(),
                LocalDateTime.now(),
                List.of());

        // 1. Redis lỗi ở bước saveCompleted sau khi MySQL đã commit -> vẫn trả đơn gốc cho client
        when(mockStore.tryAcquire(eq("920500:idem-degrade-01"), any(), eq(OrderIdempotencyService.IN_PROGRESS_LOCK_TTL)))
                .thenReturn(true);
        when(mockOrderService.placeOrderWithIdempotencyKey(request, 920_500L, "Resilience Customer", "idem-degrade-01"))
                .thenReturn(committedOrder);
        doThrow(new RuntimeException("Redis connection timeout"))
                .when(mockStore).saveCompleted(eq("920500:idem-degrade-01"), any(), eq(RedisKeys.ORDER_IDEMPOTENCY_TTL));

        OrderResponse returned = isolatedService.placeOrderIdempotently(
                "idem-degrade-01",
                request,
                920_500L,
                "Resilience Customer");
        assertSame(committedOrder, returned);

        // 2. Redis lỗi ở bước releaseIfOwner sau khi đặt đơn fail -> không nuốt BusinessException nghiệp vụ gốc
        when(mockStore.tryAcquire(eq("920500:idem-degrade-02"), any(), eq(OrderIdempotencyService.IN_PROGRESS_LOCK_TTL)))
                .thenReturn(true);
        when(mockOrderService.placeOrderWithIdempotencyKey(request, 920_500L, "Resilience Customer", "idem-degrade-02"))
                .thenThrow(new BusinessException(ErrorCode.INSUFFICIENT_STOCK, "Out of stock"));
        doThrow(new RuntimeException("Redis unreachable during release"))
                .when(mockStore).releaseIfOwner(eq("920500:idem-degrade-02"), anyString());

        BusinessException original = assertThrows(
                BusinessException.class,
                () -> isolatedService.placeOrderIdempotently(
                        "idem-degrade-02",
                        request,
                        920_500L,
                        "Resilience Customer"));
        assertEquals(ErrorCode.INSUFFICIENT_STOCK, original.getErrorCode());
        verify(mockStore).releaseIfOwner(eq("920500:idem-degrade-02"), anyString());

        // 3. RedisOrderIdempotencyStore chặn Fail-Fast bản ghi null và TTL dưới 1ms (tránh lỗi PX 0)
        IdempotencyRecord sample = IdempotencyRecord.inProgress("hash-sample", "owner-sample");
        assertThrows(IllegalArgumentException.class,
                () -> orderIdempotencyStore.tryAcquire("920500:idem-guard-01", null, Duration.ofSeconds(10)));
        assertThrows(IllegalArgumentException.class,
                () -> orderIdempotencyStore.tryAcquire("920500:idem-guard-01", sample, Duration.ofNanos(500)));
        assertThrows(IllegalArgumentException.class,
                () -> orderIdempotencyStore.saveCompleted("920500:idem-guard-01", null, Duration.ofMinutes(1)));
        assertThrows(IllegalArgumentException.class,
                () -> orderIdempotencyStore.saveCompleted("920500:idem-guard-01", sample, Duration.ofNanos(500)));
        assertThrows(IllegalArgumentException.class,
                () -> orderIdempotencyStore.releaseIfOwner("920500:idem-guard-01", "   "));
    }

    @Test
    void databaseUniqueConstraint_shouldPreventDuplicateOrdersAndReplayWhenRedisKeyIsLost() throws Exception {
        Product product = seedProduct("IDEM-IT-DB-BARRIER", "DB Barrier Monitor", "5000000.00", 10, ProductStatus.ACTIVE);
        AuthenticatedCustomer buyer = registerAndLoginCustomer("idem_it_db_barrier", "Password@123", "DB Barrier Buyer");
        String key = "idem-db-barrier-01";
        String body = objectMapper.writeValueAsString(
                new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 2))));

        // 1. Đặt đơn đầu tiên thành công (stock 10 -> 8)
        MvcResult first = mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, JwtAuthenticationFilter.BEARER_PREFIX + buyer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        long originalOrderId = objectMapper.readTree(first.getResponse().getContentAsString())
                .path("data").path("id").asLong();
        assertEquals(8, productRepository.findById(product.getId()).orElseThrow().getStock());

        // 2. Giả lập Redis bị mất key ngay sau khi MySQL commit (hoặc khóa TTL đã hết hạn)
        String redisKey = RedisKeys.orderIdempotencyKey(buyer.userId() + ":" + key);
        redisTemplate.delete(redisKey);

        // 3. Retry cùng key + cùng payload -> MySQL uk_orders_customer_idempotency chặn tạo đơn trùng,
        // rollback bước trừ kho dư và replay nguyên bản đơn gốc (stock vẫn là 8, chỉ có đúng 1 đơn trong DB)
        MvcResult replayed = mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, JwtAuthenticationFilter.BEARER_PREFIX + buyer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        long replayedOrderId = objectMapper.readTree(replayed.getResponse().getContentAsString())
                .path("data").path("id").asLong();
        assertEquals(originalOrderId, replayedOrderId);
        assertEquals(8, productRepository.findById(product.getId()).orElseThrow().getStock());
        assertEquals(1, countOrdersForCustomer(buyer.userId()));

        // 4. Xóa lại Redis key rồi gửi cùng key với payload KHÁC -> chốt chặn DB phát hiện lệch payload, trả 409 và không trừ kho
        redisTemplate.delete(redisKey);
        String differentBody = objectMapper.writeValueAsString(
                new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 3))));
        mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, JwtAuthenticationFilter.BEARER_PREFIX + buyer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(differentBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.DUPLICATE_IDEMPOTENCY_KEY.getCode()));
        assertEquals(8, productRepository.findById(product.getId()).orElseThrow().getStock());
        assertEquals(1, countOrdersForCustomer(buyer.userId()));
    }

    @Test
    void releaseIfOwner_shouldOnlyDeleteMatchingInProgressLockAndNeverDeleteCompletedRecord() {
        String scopedKey = "920599:idem-lua-cas-01";
        String ownerA = "owner-token-A";
        String ownerB = "owner-token-B";

        assertTrue(orderIdempotencyStore.tryAcquire(
                scopedKey, IdempotencyRecord.inProgress("hash-1", ownerA), Duration.ofSeconds(60)));

        // Owner khác không được phép xóa khóa của Owner A
        assertFalse(orderIdempotencyStore.releaseIfOwner(scopedKey, ownerB));
        assertTrue(orderIdempotencyStore.find(scopedKey).isPresent());

        // Chính chủ Owner A xóa thành công khóa IN_PROGRESS
        assertTrue(orderIdempotencyStore.releaseIfOwner(scopedKey, ownerA));
        assertTrue(orderIdempotencyStore.find(scopedKey).isEmpty());

        // Khi đã chuyển sang COMPLETED, Lua CAS tuyệt đối không cho phép xóa bản ghi replay
        OrderResponse done = new OrderResponse(
                888L, "ORD-LUA-01", 920_599L, "Lua Customer", OrderStatus.PENDING,
                new BigDecimal("100.00"), LocalDateTime.now(), LocalDateTime.now(), List.of());
        orderIdempotencyStore.saveCompleted(
                scopedKey, IdempotencyRecord.completed("hash-1", done), Duration.ofMinutes(5));
        assertFalse(orderIdempotencyStore.releaseIfOwner(scopedKey, ownerA));
        assertEquals(IdempotencyRecord.Status.COMPLETED, orderIdempotencyStore.find(scopedKey).orElseThrow().status());

        // Xác nhận migration V3 đã tạo đủ index idx_orders_created_at và uk_orders_customer_idempotency
        List<String> indexNames = jdbcTemplate.queryForList(
                "SELECT DISTINCT INDEX_NAME FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'orders'",
                String.class);
        assertTrue(indexNames.contains("uk_orders_customer_idempotency"));
        assertTrue(indexNames.contains("idx_orders_created_at"));
    }

    private Product seedProduct(String sku, String name, String price, int stock, ProductStatus status) {
        return productRepository.saveAndFlush(Product.builder()
                .sku(sku)
                .name(name)
                .category("IDEMPOTENCY_TEST")
                .price(new BigDecimal(price))
                .stock(stock)
                .status(status)
                .build());
    }

    private AuthenticatedCustomer registerAndLoginCustomer(String username, String password, String fullName)
            throws Exception {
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
        long userId = data.path("user").path("id").asLong();
        String accessToken = data.path("accessToken").asString();
        return new AuthenticatedCustomer(userId, accessToken);
    }

    private long countOrdersForCustomer(long customerId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE customer_id = ?",
                Long.class,
                customerId);
        return count == null ? 0L : count;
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
        // Dọn thêm key idempotency của nhóm customerId giả lập (>= 920_000) dùng trong stress test service
        Set<String> syntheticIdempotencyKeys = redisTemplate.keys("portal:order:idempotency:920*");
        if (syntheticIdempotencyKeys != null && !syntheticIdempotencyKeys.isEmpty()) {
            redisTemplate.delete(syntheticIdempotencyKeys);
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

    private record AuthenticatedCustomer(long userId, String accessToken) {
    }
}
