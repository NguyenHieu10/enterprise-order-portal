package com.enterprise.portal.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.dto.request.AdjustStockRequest;
import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.OrderItemRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.dto.request.UpdateProductRequest;
import com.enterprise.portal.dto.response.ProductResponse;
import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.security.JwtAuthenticationFilter;
import com.enterprise.portal.service.OrderIdempotencyService;
import com.enterprise.portal.service.ProductCacheService;
import com.enterprise.portal.service.impl.RedisProductCacheService;
import com.enterprise.portal.util.RedisKeys;
import jakarta.persistence.EntityManagerFactory;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Integration and concurrency tests on live MySQL 8.0 + Redis 7.2 verifying Cache-Aside,
 * TTL jitter (anti-avalanche), null-object caching (anti-penetration), single-flight (anti-stampede),
 * post-commit cache invalidation, and Fail-Open resilience.
 */
@SpringBootTest(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureMockMvc
class ProductRedisCacheTest {

    private static final String TEST_SKU_PREFIX = "CACHE-IT-";
    private static final String TEST_USERNAME_PREFIX = "cache_it_";
    private static final long MISSING_PRODUCT_ID = 999_888L;

    private final ProductCacheService productCacheService;
    private final ProductRepository productRepository;
    private final EntityManagerFactory entityManagerFactory;
    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redisTemplate;
    private final MongoTemplate mongoTemplate;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    ProductRedisCacheTest(
            ProductCacheService productCacheService,
            ProductRepository productRepository,
            EntityManagerFactory entityManagerFactory,
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            StringRedisTemplate redisTemplate,
            MongoTemplate mongoTemplate,
            JdbcTemplate jdbcTemplate) {
        this.productCacheService = productCacheService;
        this.productRepository = productRepository;
        this.entityManagerFactory = entityManagerFactory;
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
    void getProduct_cacheAsideMissThenHit_shouldQueryMysqlOnceAndApplyTtlJitter() throws Exception {
        Product product = seedProduct(
                "CACHE-IT-HIT-1", "Cached Laptop", "ELECTRONICS", "1299.00", 10, ProductStatus.ACTIVE);
        AuthenticatedUser customer = registerAndLogin("cache_it_hit_cust", "Cache Hit Customer", null);

        // Lần 1 (Cache Miss): phải đọc từ MySQL và ghi vào Redis với TTL nằm trong [600s, 660s] (có jitter)
        hibernateStatistics().clear();
        mockMvc.perform(get("/api/v1/products/{id}", product.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sku").value("CACHE-IT-HIT-1"))
                .andExpect(jsonPath("$.data.price").value(1299.00));

        assertTrue(hibernateStatistics().getEntityLoadCount() >= 1);
        String dataKey = RedisKeys.productCacheKey(product.getId());
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));

        Long ttlMs = redisTemplate.getExpire(dataKey, TimeUnit.MILLISECONDS);
        assertNotNull(ttlMs);
        // Cho phép sai số thời gian thực thi vài trăm ms khi jitter = 0 (cận dưới 595s, cận trên 660s)
        assertTrue(ttlMs >= 595_000L && ttlMs <= 660_000L, () -> "Unexpected TTL ms: " + ttlMs);

        // Lần 2 (Cache Hit): đọc thẳng từ Redis -> 0 entity load và 0 SQL chạm MySQL
        hibernateStatistics().clear();
        mockMvc.perform(get("/api/v1/products/{id}", product.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sku").value("CACHE-IT-HIT-1"))
                .andExpect(jsonPath("$.data.stock").value(10));

        assertEquals(0L, hibernateStatistics().getEntityLoadCount());
        assertEquals(0L, hibernateStatistics().getPrepareStatementCount());
    }

    @Test
    void getProduct_nonExistentId_shouldCacheNullMarkerAndPreventCachePenetration() throws Exception {
        AuthenticatedUser customer = registerAndLogin("cache_it_null_cust", "Cache Null Customer", null);

        // Lần 1: ID không tồn tại -> trả 404 và ghi null-marker "NULL" với TTL <= 60s
        mockMvc.perform(get("/api/v1/products/{id}", MISSING_PRODUCT_ID)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ErrorCode.PRODUCT_NOT_FOUND.getCode()));

        String nullKey = RedisKeys.productNullCacheKey(MISSING_PRODUCT_ID);
        assertEquals(RedisProductCacheService.NULL_MARKER_VALUE, redisTemplate.opsForValue().get(nullKey));
        Long ttlSeconds = redisTemplate.getExpire(nullKey, TimeUnit.SECONDS);
        assertNotNull(ttlSeconds);
        assertTrue(ttlSeconds > 0L && ttlSeconds <= RedisKeys.PRODUCT_NULL_CACHE_TTL.getSeconds());

        // 5 lần gọi tiếp theo trúng null-marker trên Redis -> 0 SQL chạm MySQL (chặn Cache Penetration)
        hibernateStatistics().clear();
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(get("/api/v1/products/{id}", MISSING_PRODUCT_ID)
                            .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value(ErrorCode.PRODUCT_NOT_FOUND.getCode()));
        }
        assertEquals(0L, hibernateStatistics().getPrepareStatementCount());
    }

    @Test
    void productAndOrderMutations_shouldEvictCacheOnlyAfterCommitAndNeverOnRollback() throws Exception {
        Product product = seedProduct(
                "CACHE-IT-INV-1", "Invalidation Monitor", "ELECTRONICS", "100.00", 10, ProductStatus.ACTIVE);
        AuthenticatedUser customer = registerAndLogin("cache_it_inv_cust", "Inv Customer", null);
        AuthenticatedUser staff = registerAndLogin("cache_it_inv_staff", "Inv Staff", Role.ROLE_STAFF);
        AuthenticatedUser admin = registerAndLogin("cache_it_inv_admin", "Inv Admin", Role.ROLE_ADMIN);
        String dataKey = RedisKeys.productCacheKey(product.getId());

        // 1. Warm cache
        mockMvc.perform(get("/api/v1/products/{id}", product.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.price").value(100.00));
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));

        // 2. PUT update giá -> xóa cache ngay sau commit -> GET đọc ra giá mới 150.00
        mockMvc.perform(put("/api/v1/products/{id}", product.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staff.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new UpdateProductRequest(
                                "Invalidation Monitor V2",
                                "ELECTRONICS",
                                new BigDecimal("150.00"),
                                ProductStatus.ACTIVE))))
                .andExpect(status().isOk());
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));

        mockMvc.perform(get("/api/v1/products/{id}", product.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.price").value(150.00));
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));

        // 3. PATCH adjustStock delta=-2 -> xóa cache -> GET thấy stock=8
        mockMvc.perform(patch("/api/v1/products/{id}/stock", product.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staff.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new AdjustStockRequest(-2))))
                .andExpect(status().isOk());
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));

        mockMvc.perform(get("/api/v1/products/{id}", product.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stock").value(8));
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));

        // 4. Đặt đơn thất bại mua 100 (rollback 409 INSUFFICIENT_STOCK) -> AFTER_COMMIT không chạy, cache VẪN NGUYÊN
        mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, "cache-order-fail-01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 100))))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.INSUFFICIENT_STOCK.getCode()));
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));

        // 5. Đặt đơn thành công mua 3 -> xóa cache -> GET thấy stock=5
        MvcResult orderResult = mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, "cache-order-ok-01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 3))))))
                .andExpect(status().isCreated())
                .andReturn();
        long orderId = objectMapper.readTree(orderResult.getResponse().getContentAsString())
                .path("data").path("id").asLong();
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));

        mockMvc.perform(get("/api/v1/products/{id}", product.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stock").value(5));
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));

        // 6. Hủy đơn hoàn kho -> xóa cache -> GET thấy stock=8
        mockMvc.perform(post("/api/v1/orders/{id}/cancel", orderId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                .andExpect(status().isOk());
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));

        mockMvc.perform(get("/api/v1/products/{id}", product.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stock").value(8));
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));

        // 7. ADMIN soft-delete DISCONTINUED -> xóa cache -> GET thấy status=DISCONTINUED
        mockMvc.perform(delete("/api/v1/products/{id}", product.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + admin.accessToken()))
                .andExpect(status().isOk());
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));

        mockMvc.perform(get("/api/v1/products/{id}", product.getId())
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(ProductStatus.DISCONTINUED.name()));
    }

    @Test
    void concurrentCacheMiss_20ThreadsSameProduct_shouldExecuteDbLoaderExactlyOnceViaSingleFlight()
            throws Exception {
        long syntheticProductId = 888_001L;
        ProductResponse expected = new ProductResponse(
                syntheticProductId,
                "CACHE-IT-SF-1",
                "Single Flight SSD",
                "STORAGE",
                new BigDecimal("199.00"),
                25,
                ProductStatus.ACTIVE,
                LocalDateTime.now(),
                LocalDateTime.now());

        int threadCount = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);
        AtomicInteger dbCalls = new AtomicInteger();
        List<ProductResponse> responses = new CopyOnWriteArrayList<>();
        List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

        try {
            for (int i = 0; i < threadCount; i++) {
                pool.execute(() -> {
                    readyLatch.countDown();
                    try {
                        startLatch.await();
                        Optional<ProductResponse> result = productCacheService.getOrLoad(syntheticProductId, () -> {
                            dbCalls.incrementAndGet();
                            // Giữ leader trong 80ms để 19 luồng còn lại cùng bám vào CompletableFuture single-flight
                            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(80));
                            return Optional.of(expected);
                        });
                        result.ifPresent(responses::add);
                    } catch (Throwable ex) {
                        unexpectedErrors.add(ex);
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            assertTrue(readyLatch.await(10, TimeUnit.SECONDS), "Worker threads failed to initialize");
            startLatch.countDown();
            assertTrue(doneLatch.await(30, TimeUnit.SECONDS), "Single-flight test timed out");
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
            redisTemplate.delete(List.of(
                    RedisKeys.productCacheKey(syntheticProductId),
                    RedisKeys.productNullCacheKey(syntheticProductId)));
        }

        assertTrue(unexpectedErrors.isEmpty(), () -> "Unexpected errors: " + unexpectedErrors);
        assertEquals(threadCount, responses.size());
        assertEquals(1, dbCalls.get(), "Single-flight must invoke dbLoader exactly once under 20 concurrent misses");
        for (ProductResponse item : responses) {
            assertEquals(expected.sku(), item.sku());
            assertEquals(0, expected.price().compareTo(item.price()));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisFailureAndCorruptedJson_shouldFailOpenToMysqlAndSelfHeal() throws Exception {
        // 1. Fail-Open + Single-Flight khi Redis sập: 10 luồng song song vẫn chỉ gọi dbLoader đúng 1 lần
        StringRedisTemplate failingRedis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> failingOps = mock(ValueOperations.class);
        when(failingRedis.opsForValue()).thenReturn(failingOps);
        when(failingOps.multiGet(anyCollection())).thenThrow(new QueryTimeoutException("Redis read timeout"));
        when(failingRedis.execute(any(), anyList(), any())).thenThrow(new QueryTimeoutException("Redis script timeout"));

        RedisProductCacheService isolatedCache = new RedisProductCacheService(failingRedis, objectMapper);
        ProductResponse fallbackProduct = new ProductResponse(
                1L,
                "CACHE-IT-FO-1",
                "Fail-Open Keyboard",
                "ACCESSORIES",
                new BigDecimal("89.00"),
                15,
                ProductStatus.ACTIVE,
                LocalDateTime.now(),
                LocalDateTime.now());

        int threadCount = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);
        AtomicInteger degradedDbCalls = new AtomicInteger();
        List<ProductResponse> degradedResponses = new CopyOnWriteArrayList<>();
        List<Throwable> degradedErrors = new CopyOnWriteArrayList<>();

        try {
            for (int i = 0; i < threadCount; i++) {
                pool.execute(() -> {
                    readyLatch.countDown();
                    try {
                        startLatch.await();
                        isolatedCache.getOrLoad(1L, () -> {
                            degradedDbCalls.incrementAndGet();
                            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(60));
                            return Optional.of(fallbackProduct);
                        }).ifPresent(degradedResponses::add);
                    } catch (Throwable ex) {
                        degradedErrors.add(ex);
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }
            assertTrue(readyLatch.await(10, TimeUnit.SECONDS));
            startLatch.countDown();
            assertTrue(doneLatch.await(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        assertTrue(degradedErrors.isEmpty(), () -> "Unexpected degraded errors: " + degradedErrors);
        assertEquals(threadCount, degradedResponses.size());
        assertEquals(1, degradedDbCalls.get(), "Single-flight must still protect MySQL when Redis is degraded");
        isolatedCache.evictAll(List.of(1L));

        // 2. Self-Healing: cả JSON rác "{corrupted-json" lẫn JSON literal "null" đều tự xóa và nạp lại sạch từ MySQL
        Product product = seedProduct(
                "CACHE-IT-HEAL-1", "Self Healing Mouse", "ACCESSORIES", "49.00", 7, ProductStatus.ACTIVE);
        AuthenticatedUser customer = registerAndLogin("cache_it_heal_cust", "Heal Customer", null);
        String dataKey = RedisKeys.productCacheKey(product.getId());

        for (String badPayload : List.of("{corrupted-json", "null")) {
            redisTemplate.opsForValue().set(dataKey, badPayload, Duration.ofMinutes(5));

            mockMvc.perform(get("/api/v1/products/{id}", product.getId())
                            .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + customer.accessToken()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.sku").value("CACHE-IT-HEAL-1"))
                    .andExpect(jsonPath("$.data.stock").value(7));

            String healedJson = redisTemplate.opsForValue().get(dataKey);
            assertNotNull(healedJson);
            ProductResponse healed = objectMapper.readValue(healedJson, ProductResponse.class);
            assertEquals("CACHE-IT-HEAL-1", healed.sku());
            assertEquals(7, healed.stock());
        }
    }

    @Test
    void evictAll_shouldClearBothDataAndNullKeysInBatch() {
        long targetId = 888_002L;
        String dataKey = RedisKeys.productCacheKey(targetId);
        String nullKey = RedisKeys.productNullCacheKey(targetId);

        redisTemplate.opsForValue().set(dataKey, "{\"id\":888002}", Duration.ofMinutes(5));
        redisTemplate.opsForValue().set(nullKey, RedisProductCacheService.NULL_MARKER_VALUE, Duration.ofMinutes(1));
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(nullKey)));

        productCacheService.evictAll(List.of(targetId));

        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(nullKey)));

        // Xác minh Fail-Fast tham số đầu vào và không bị kẹt poisoned future sau khi dbLoader ném lỗi
        assertThrows(IllegalArgumentException.class, () -> productCacheService.getOrLoad(0L, Optional::empty));
        assertThrows(IllegalArgumentException.class, () -> productCacheService.getOrLoad(targetId, null));

        IllegalStateException dbError = assertThrows(
                IllegalStateException.class,
                () -> productCacheService.getOrLoad(targetId, () -> {
                    throw new IllegalStateException("Transient DB failure");
                }));
        assertEquals("Transient DB failure", dbError.getMessage());

        // Lượt gọi tiếp theo sau khi leader thất bại vẫn chạy sạch và nạp cache thành công
        ProductResponse recovered = new ProductResponse(
                targetId,
                "CACHE-IT-REC-1",
                "Recovered Item",
                "TEST",
                new BigDecimal("10.00"),
                3,
                ProductStatus.ACTIVE,
                LocalDateTime.now(),
                LocalDateTime.now());
        Optional<ProductResponse> afterRecovery = productCacheService.getOrLoad(targetId, () -> Optional.of(recovered));
        assertTrue(afterRecovery.isPresent());
        assertEquals("CACHE-IT-REC-1", afterRecovery.get().sku());
    }

    @Test
    void slowReadMiss_shouldNotWriteStaleDataToRedisAfterConcurrentEviction() {
        long targetId = 888_003L;
        String dataKey = RedisKeys.productCacheKey(targetId);
        ProductResponse staleSnapshot = new ProductResponse(
                targetId, "CACHE-IT-RACE", "Old Price", "TEST",
                new BigDecimal("100.00"), 10, ProductStatus.ACTIVE,
                LocalDateTime.now(), LocalDateTime.now());
        ProductResponse freshSnapshot = new ProductResponse(
                targetId, "CACHE-IT-RACE", "New Price", "TEST",
                new BigDecimal("250.00"), 8, ProductStatus.ACTIVE,
                LocalDateTime.now(), LocalDateTime.now());

        // Mô phỏng Read-Miss đọc phải dòng cũ đúng lúc Writer commit + gọi evict() tăng versionKey
        Optional<ProductResponse> firstRead = productCacheService.getOrLoad(targetId, () -> {
            productCacheService.evict(targetId);
            return Optional.of(staleSnapshot);
        });
        assertTrue(firstRead.isPresent());
        assertEquals(0, new BigDecimal("100.00").compareTo(firstRead.get().price()));

        // Lua CAS phát hiện versionKey đã thay đổi nên TỪ CHỐI ghi snapshot cũ vào Redis (tránh stale cache 11 phút)
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));

        // Request kế tiếp đọc bản mới nhất và nạp vào Redis sạch sẽ
        Optional<ProductResponse> secondRead = productCacheService.getOrLoad(targetId, () -> Optional.of(freshSnapshot));
        assertTrue(secondRead.isPresent());
        assertEquals(0, new BigDecimal("250.00").compareTo(secondRead.get().price()));
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(dataKey)));
    }

    private Statistics hibernateStatistics() {
        return entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    }

    private Product seedProduct(String sku, String name, String category, String price, int stock, ProductStatus status) {
        return productRepository.saveAndFlush(Product.builder()
                .sku(sku)
                .name(name)
                .category(category)
                .price(new BigDecimal(price))
                .stock(stock)
                .status(status)
                .build());
    }

    private AuthenticatedUser registerAndLogin(String username, String fullName, String extraRole) throws Exception {
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new RegisterRequest(username, "CachePass@123", fullName))))
                .andExpect(status().isCreated());

        if (extraRole != null) {
            jdbcTemplate.update(
                    """
                    INSERT INTO user_roles (user_id, role_id)
                    SELECT u.id, r.id
                      FROM users u
                      JOIN roles r ON r.code = ?
                     WHERE u.username = ?
                    """,
                    extraRole,
                    username);
        }

        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(username, "CachePass@123"))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(loginResult.getResponse().getContentAsString()).path("data");
        return new AuthenticatedUser(data.path("user").path("id").asLong(), data.path("accessToken").asString());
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

        List<Long> productIds = jdbcTemplate.queryForList(
                "SELECT id FROM products WHERE sku LIKE ?",
                Long.class,
                TEST_SKU_PREFIX + "%");
        for (Long productId : productIds) {
            redisTemplate.delete(List.of(
                    RedisKeys.productCacheKey(productId),
                    RedisKeys.productNullCacheKey(productId),
                    RedisKeys.productCacheVersionKey(productId)));
        }
        redisTemplate.delete(List.of(
                RedisKeys.productCacheKey(MISSING_PRODUCT_ID),
                RedisKeys.productNullCacheKey(MISSING_PRODUCT_ID),
                RedisKeys.productCacheVersionKey(MISSING_PRODUCT_ID),
                RedisKeys.productCacheKey(888_001L),
                RedisKeys.productNullCacheKey(888_001L),
                RedisKeys.productCacheVersionKey(888_001L),
                RedisKeys.productCacheKey(888_002L),
                RedisKeys.productNullCacheKey(888_002L),
                RedisKeys.productCacheVersionKey(888_002L),
                RedisKeys.productCacheKey(888_003L),
                RedisKeys.productNullCacheKey(888_003L),
                RedisKeys.productCacheVersionKey(888_003L)));

        jdbcTemplate.update(
                "DELETE ur FROM user_roles ur JOIN users u ON ur.user_id = u.id WHERE u.username LIKE ?",
                TEST_USERNAME_PREFIX + "%");
        jdbcTemplate.update("DELETE FROM users WHERE username LIKE ?", TEST_USERNAME_PREFIX + "%");
        jdbcTemplate.update("DELETE FROM products WHERE sku LIKE ?", TEST_SKU_PREFIX + "%");
    }

    private record AuthenticatedUser(long userId, String accessToken) {
    }
}
