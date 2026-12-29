package com.enterprise.portal.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.aop.InMemoryRateLimitStore;
import com.enterprise.portal.dto.request.CancelOrderRequest;
import com.enterprise.portal.dto.request.OrderItemRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.response.OrderResponse;
import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.entity.mysql.UserStatus;
import com.enterprise.portal.event.MongoOrderAuditWriter;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.observability.LatencyStats;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.security.PortalUserDetails;
import com.enterprise.portal.service.OrderIdempotencyService;
import com.enterprise.portal.service.OrderService;
import com.enterprise.portal.service.StockDeductionStrategy;
import com.enterprise.portal.util.RedisKeys;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * High-concurrency flash-sale and stock-conservation tests running on the shared
 * Singleton Testcontainers 2.0.5 stack (reusing the exact Spring {@code ApplicationContext}
 * from {@link AbstractTestcontainersIntegrationTest}).
 */
class OrderFlashSaleConcurrencyTestcontainersTest extends AbstractTestcontainersIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(OrderFlashSaleConcurrencyTestcontainersTest.class);
    private static final String TEST_SKU_PREFIX = "TC-CONC-";
    private static final long BUYER_ID_MIN = 600_000L;
    private static final long BUYER_ID_MAX = 600_999L;
    private static final Duration ASYNC_AUDIT_TIMEOUT = Duration.ofSeconds(10);

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final OrderService orderService;
    private final ProductRepository productRepository;
    private final DataSource dataSource;
    private final StringRedisTemplate redisTemplate;
    private final MongoTemplate mongoTemplate;
    private final JdbcTemplate jdbcTemplate;
    private final InMemoryRateLimitStore inMemoryRateLimitStore;

    @Autowired
    OrderFlashSaleConcurrencyTestcontainersTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            OrderService orderService,
            ProductRepository productRepository,
            DataSource dataSource,
            StringRedisTemplate redisTemplate,
            MongoTemplate mongoTemplate,
            JdbcTemplate jdbcTemplate,
            InMemoryRateLimitStore inMemoryRateLimitStore) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.orderService = orderService;
        this.productRepository = productRepository;
        this.dataSource = dataSource;
        this.redisTemplate = redisTemplate;
        this.mongoTemplate = mongoTemplate;
        this.jdbcTemplate = jdbcTemplate;
        this.inMemoryRateLimitStore = inMemoryRateLimitStore;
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
    @DisplayName("CONC-TC-01: 50 concurrent HTTP MockMvc buyers competing for stock 5 never oversell and evict Redis cache")
    void flashSale50ConcurrentHttpBuyersForStock5_shouldSellExactly5AndMaintainPolyglotConsistency()
            throws Exception {
        final int totalBuyers = 50;
        final int initialStock = 5;

        Product hotProduct = seedProduct(TEST_SKU_PREFIX + "FS-01", "Flash Sale Flagship GPU", "1999.00", initialStock);
        Long productId = hotProduct.getId();

        // Làm ấm Redis cache trước khi mở bán để xác minh listener AFTER_COMMIT evict sạch cache cũ
        PortalUserDetails warmer = customerPrincipal(600_990L, "tc_conc_warmer");
        mockMvc.perform(get("/api/v1/products/{id}", productId).with(user(warmer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stock").value(initialStock));
        String productCacheKey = RedisKeys.productCacheKey(productId);
        assertThat(redisTemplate.hasKey(productCacheKey)).isTrue();

        String requestBody = objectMapper.writeValueAsString(
                new PlaceOrderRequest(List.of(new OrderItemRequest(productId, 1))));

        ExecutorService executor = Executors.newFixedThreadPool(totalBuyers);
        CountDownLatch readyLatch = new CountDownLatch(totalBuyers);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(totalBuyers);

        AtomicInteger created201Count = new AtomicInteger();
        AtomicInteger insufficientStock409Count = new AtomicInteger();
        ConcurrentLinkedQueue<Long> createdOrderIds = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Long> latencyNanos = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<String> unexpectedOutcomes = new ConcurrentLinkedQueue<>();

        try {
            for (int i = 0; i < totalBuyers; i++) {
                final int buyerIndex = i;
                final PortalUserDetails buyer = customerPrincipal(BUYER_ID_MIN + i, "tc_conc_buyer_" + i);
                final String idempotencyKey = "tc-conc-fs-" + buyerIndex;

                executor.execute(() -> {
                    readyLatch.countDown();
                    try {
                        if (!startLatch.await(15, TimeUnit.SECONDS)) {
                            unexpectedOutcomes.add("buyer=" + buyerIndex + " startLatch timeout");
                            return;
                        }
                        long startedNanos = System.nanoTime();
                        MvcResult result = mockMvc.perform(post("/api/v1/orders")
                                        .with(user(buyer))
                                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(requestBody))
                                .andReturn();
                        latencyNanos.add(Math.max(0L, System.nanoTime() - startedNanos));

                        int httpStatus = result.getResponse().getStatus();
                        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
                        if (httpStatus == HttpStatus.CREATED.value()) {
                            created201Count.incrementAndGet();
                            createdOrderIds.add(body.path("data").path("id").asLong());
                        } else if (httpStatus == HttpStatus.CONFLICT.value()
                                && ErrorCode.INSUFFICIENT_STOCK.getCode().equals(body.path("code").asString())) {
                            insufficientStock409Count.incrementAndGet();
                        } else {
                            unexpectedOutcomes.add("buyer=" + buyerIndex + " status=" + httpStatus
                                    + " code=" + body.path("code").asString());
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        unexpectedOutcomes.add("buyer=" + buyerIndex + " interrupted");
                    } catch (Exception ex) {
                        unexpectedOutcomes.add("buyer=" + buyerIndex + " error="
                                + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            assertThat(readyLatch.await(15, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();
            assertThat(doneLatch.await(45, TimeUnit.SECONDS)).isTrue();
        } finally {
            shutdownExecutor(executor);
        }

        assertThat(unexpectedOutcomes).isEmpty();
        assertThat(created201Count.get()).isEqualTo(initialStock);
        assertThat(insufficientStock409Count.get()).isEqualTo(totalBuyers - initialStock);

        Product reloaded = productRepository.findById(productId).orElseThrow();
        assertThat(reloaded.getStock()).isZero();
        assertThat(reloaded.getStatus()).isEqualTo(ProductStatus.OUT_OF_STOCK);

        Integer persistedOrderCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE customer_id BETWEEN ? AND ?",
                Integer.class,
                BUYER_ID_MIN,
                BUYER_ID_MAX);
        assertThat(persistedOrderCount).isEqualTo(initialStock);

        // Cache cũ đã bị evict ở AFTER_COMMIT và lượt đọc mới phải phản ánh đúng trạng thái OUT_OF_STOCK
        assertThat(redisTemplate.hasKey(productCacheKey)).isFalse();
        mockMvc.perform(get("/api/v1/products/{id}", productId).with(user(warmer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stock").value(0))
                .andExpect(jsonPath("$.data.status").value(ProductStatus.OUT_OF_STOCK.name()));

        List<Long> orderIdList = new ArrayList<>(createdOrderIds);
        assertThat(orderIdList).hasSize(initialStock);
        awaitAuditLogsForOrders(orderIdList, initialStock);
        long createdAuditCount = mongoTemplate.count(
                Query.query(Criteria.where("orderId").in(orderIdList)
                        .and("action").is(MongoOrderAuditWriter.ACTION_CREATED)),
                OrderAuditLog.class);
        assertThat(createdAuditCount).isEqualTo(initialStock);

        LatencyStats stats = LatencyStats.fromNanos(new ArrayList<>(latencyNanos));
        log.info(
                "CONC-TC-01 50-thread HTTP Flash Sale stats: count={}, minMs={}, avgMs={}, p50Ms={}, p95Ms={}, p99Ms={}, maxMs={}",
                stats.count(), stats.minMs(), stats.avgMs(), stats.p50Ms(), stats.p95Ms(), stats.p99Ms(), stats.maxMs());
        assertThat(stats.count()).isEqualTo(totalBuyers);
        assertThat(stats.p95Ms()).isGreaterThan(0.0);
        assertThat(stats.p99Ms()).isGreaterThanOrEqualTo(stats.p95Ms());

        HikariDataSource hikariDataSource = dataSource.unwrap(HikariDataSource.class);
        HikariPoolMXBean poolMxBean = hikariDataSource.getHikariPoolMXBean();
        assertThat(poolMxBean).isNotNull();
        assertThat(poolMxBean.getActiveConnections()).isZero();
    }

    @Test
    @DisplayName("CONC-TC-02: 50 concurrent mixed retry storm (10 buyers x 5 duplicate clicks) for stock 5 creates at most 1 order per buyer")
    void flashSale50ConcurrentMixedRetryStorm_shouldPreventOversellingAndDuplicateOrdersPerBuyer() throws Exception {
        final int distinctBuyers = 10;
        final int clicksPerBuyer = 5;
        final int totalThreads = distinctBuyers * clicksPerBuyer;
        final int initialStock = 5;

        Product hotProduct = seedProduct(TEST_SKU_PREFIX + "STORM-02", "Retry Storm Laptop", "1499.00", initialStock);
        String requestBody = objectMapper.writeValueAsString(
                new PlaceOrderRequest(List.of(new OrderItemRequest(hotProduct.getId(), 1))));

        ExecutorService executor = Executors.newFixedThreadPool(totalThreads);
        CountDownLatch readyLatch = new CountDownLatch(totalThreads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(totalThreads);

        AtomicInteger createdOrReplayed201 = new AtomicInteger();
        AtomicInteger expected409 = new AtomicInteger();
        ConcurrentLinkedQueue<String> unexpectedOutcomes = new ConcurrentLinkedQueue<>();

        try {
            for (int buyerIdx = 0; buyerIdx < distinctBuyers; buyerIdx++) {
                final long userId = 600_100L + buyerIdx;
                final PortalUserDetails buyer = customerPrincipal(userId, "tc_conc_storm_" + buyerIdx);
                final String sharedIdempotencyKey = "tc-conc-storm-buyer-" + buyerIdx;

                for (int click = 0; click < clicksPerBuyer; click++) {
                    final int clickIdx = click;
                    executor.execute(() -> {
                        readyLatch.countDown();
                        try {
                            if (!startLatch.await(15, TimeUnit.SECONDS)) {
                                unexpectedOutcomes.add("userId=" + userId + " click=" + clickIdx + " startLatch timeout");
                                return;
                            }
                            MvcResult result = mockMvc.perform(post("/api/v1/orders")
                                            .with(user(buyer))
                                            .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, sharedIdempotencyKey)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(requestBody))
                                    .andReturn();

                            int httpStatus = result.getResponse().getStatus();
                            JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
                            String code = body.path("code").asString();
                            if (httpStatus == HttpStatus.CREATED.value()) {
                                createdOrReplayed201.incrementAndGet();
                            } else if (httpStatus == HttpStatus.CONFLICT.value()
                                    && (ErrorCode.INSUFFICIENT_STOCK.getCode().equals(code)
                                            || ErrorCode.DUPLICATE_IDEMPOTENCY_KEY.getCode().equals(code))) {
                                expected409.incrementAndGet();
                            } else {
                                unexpectedOutcomes.add("userId=" + userId + " click=" + clickIdx
                                        + " status=" + httpStatus + " code=" + code);
                            }
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            unexpectedOutcomes.add("userId=" + userId + " click=" + clickIdx + " interrupted");
                        } catch (Exception ex) {
                            unexpectedOutcomes.add("userId=" + userId + " click=" + clickIdx + " error="
                                    + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                        } finally {
                            doneLatch.countDown();
                        }
                    });
                }
            }

            assertThat(readyLatch.await(15, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();
            assertThat(doneLatch.await(45, TimeUnit.SECONDS)).isTrue();
        } finally {
            shutdownExecutor(executor);
        }

        assertThat(unexpectedOutcomes).isEmpty();
        assertThat(createdOrReplayed201.get() + expected409.get()).isEqualTo(totalThreads);
        assertThat(createdOrReplayed201.get()).isBetween(initialStock, initialStock * clicksPerBuyer);
        assertThat(expected409.get()).isGreaterThanOrEqualTo((distinctBuyers - initialStock) * clicksPerBuyer);

        Product reloaded = productRepository.findById(hotProduct.getId()).orElseThrow();
        assertThat(reloaded.getStock()).isZero();
        assertThat(reloaded.getStatus()).isEqualTo(ProductStatus.OUT_OF_STOCK);

        List<Long> orderIds = jdbcTemplate.queryForList(
                "SELECT id FROM orders WHERE customer_id BETWEEN 600100 AND 600109",
                Long.class);
        Integer distinctWinningBuyers = jdbcTemplate.queryForObject(
                "SELECT COUNT(DISTINCT customer_id) FROM orders WHERE customer_id BETWEEN 600100 AND 600109",
                Integer.class);
        assertThat(orderIds).hasSize(initialStock);
        assertThat(distinctWinningBuyers).isEqualTo(initialStock);

        awaitAuditLogsForOrders(orderIds, initialStock);
        long createdAuditCount = mongoTemplate.count(
                Query.query(Criteria.where("orderId").in(orderIds)
                        .and("action").is(MongoOrderAuditWriter.ACTION_CREATED)),
                OrderAuditLog.class);
        assertThat(createdAuditCount).isEqualTo(initialStock);
    }

    @Test
    @DisplayName("CONC-TC-03: Concurrent 20 buyers vs 5 cancellations obeys exact Stock Conservation Law without deadlock")
    void concurrentBuyersAndCancellations_shouldPreserveStockConservationInvariant() throws Exception {
        final int initialTotalStock = 10;
        final int preCreatedOrdersCount = 5;
        final int concurrentNewBuyers = 20;
        final int totalThreads = preCreatedOrdersCount + concurrentNewBuyers;

        Product product = seedProduct(TEST_SKU_PREFIX + "CONS-03", "Stock Conservation Monitor", "500.00", initialTotalStock);
        Long productId = product.getId();
        String placeBody = objectMapper.writeValueAsString(
                new PlaceOrderRequest(List.of(new OrderItemRequest(productId, 1))));
        String cancelBody = objectMapper.writeValueAsString(new CancelOrderRequest("Concurrent cancel in CONC-TC-03"));

        // Tạo sẵn 5 đơn PENDING (stock từ 10 -> 5) trước khi bắn song song 5 luồng hủy và 20 luồng mua mới
        List<Long> preCreatedOrderIds = new ArrayList<>();
        List<PortalUserDetails> preOrderOwners = new ArrayList<>();
        for (int i = 0; i < preCreatedOrdersCount; i++) {
            PortalUserDetails owner = customerPrincipal(600_500L + i, "tc_conc_owner_" + i);
            MvcResult createdResult = mockMvc.perform(post("/api/v1/orders")
                            .with(user(owner))
                            .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, "tc-conc-pre-" + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(placeBody))
                    .andExpect(status().isCreated())
                    .andReturn();
            long orderId = objectMapper.readTree(createdResult.getResponse().getContentAsString())
                    .path("data")
                    .path("id")
                    .asLong();
            preCreatedOrderIds.add(orderId);
            preOrderOwners.add(owner);
        }
        assertThat(productRepository.findById(productId).orElseThrow().getStock()).isEqualTo(5);

        ExecutorService executor = Executors.newFixedThreadPool(totalThreads);
        CountDownLatch readyLatch = new CountDownLatch(totalThreads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(totalThreads);

        AtomicInteger cancelledCount = new AtomicInteger();
        AtomicInteger newBuyerCreatedCount = new AtomicInteger();
        ConcurrentLinkedQueue<String> unexpectedOutcomes = new ConcurrentLinkedQueue<>();

        try {
            // 5 luồng hủy 5 đơn sẵn có song song
            for (int i = 0; i < preCreatedOrdersCount; i++) {
                final long orderId = preCreatedOrderIds.get(i);
                final PortalUserDetails owner = preOrderOwners.get(i);
                executor.execute(() -> {
                    readyLatch.countDown();
                    try {
                        if (!startLatch.await(15, TimeUnit.SECONDS)) {
                            unexpectedOutcomes.add("cancel orderId=" + orderId + " startLatch timeout");
                            return;
                        }
                        MvcResult result = mockMvc.perform(post("/api/v1/orders/{id}/cancel", orderId)
                                        .with(user(owner))
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(cancelBody))
                                .andReturn();
                        int httpStatus = result.getResponse().getStatus();
                        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
                        if (httpStatus == HttpStatus.OK.value()
                                && OrderStatus.CANCELLED.name().equals(body.path("data").path("status").asString())) {
                            cancelledCount.incrementAndGet();
                        } else {
                            unexpectedOutcomes.add("cancel orderId=" + orderId
                                    + " status=" + httpStatus + " code=" + body.path("code").asString());
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        unexpectedOutcomes.add("cancel orderId=" + orderId + " interrupted");
                    } catch (Exception ex) {
                        unexpectedOutcomes.add("cancel orderId=" + orderId + " error="
                                + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            // 20 luồng khách mới đồng thời tranh mua trong lúc 5 luồng hủy đang hoàn kho
            for (int i = 0; i < concurrentNewBuyers; i++) {
                final int buyerIdx = i;
                final PortalUserDetails buyer = customerPrincipal(600_600L + i, "tc_conc_cons_" + i);
                final String idempotencyKey = "tc-conc-cons-buy-" + i;
                executor.execute(() -> {
                    readyLatch.countDown();
                    try {
                        if (!startLatch.await(15, TimeUnit.SECONDS)) {
                            unexpectedOutcomes.add("newBuyer=" + buyerIdx + " startLatch timeout");
                            return;
                        }
                        MvcResult result = mockMvc.perform(post("/api/v1/orders")
                                        .with(user(buyer))
                                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(placeBody))
                                .andReturn();
                        int httpStatus = result.getResponse().getStatus();
                        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
                        if (httpStatus == HttpStatus.CREATED.value()) {
                            newBuyerCreatedCount.incrementAndGet();
                        } else if (!(httpStatus == HttpStatus.CONFLICT.value()
                                && ErrorCode.INSUFFICIENT_STOCK.getCode().equals(body.path("code").asString()))) {
                            unexpectedOutcomes.add("newBuyer=" + buyerIdx
                                    + " status=" + httpStatus + " code=" + body.path("code").asString());
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        unexpectedOutcomes.add("newBuyer=" + buyerIdx + " interrupted");
                    } catch (Exception ex) {
                        unexpectedOutcomes.add("newBuyer=" + buyerIdx + " error="
                                + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            assertThat(readyLatch.await(15, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();
            assertThat(doneLatch.await(45, TimeUnit.SECONDS)).isTrue();
        } finally {
            shutdownExecutor(executor);
        }

        assertThat(unexpectedOutcomes).isEmpty();
        assertThat(cancelledCount.get()).isEqualTo(preCreatedOrdersCount);

        Product reloaded = productRepository.findById(productId).orElseThrow();
        int finalStock = reloaded.getStock();
        Integer totalActivePurchasedQty = jdbcTemplate.queryForObject(
                """
                SELECT COALESCE(SUM(oi.quantity), 0)
                  FROM order_items oi
                  JOIN orders o ON o.id = oi.order_id
                 WHERE oi.product_id = ?
                   AND o.customer_id BETWEEN ? AND ?
                   AND o.status <> 'CANCELLED'
                """,
                Integer.class,
                productId,
                BUYER_ID_MIN,
                BUYER_ID_MAX);

        assertThat(finalStock).isBetween(0, initialTotalStock);
        assertThat(reloaded.getStatus())
                .isEqualTo(finalStock == 0 ? ProductStatus.OUT_OF_STOCK : ProductStatus.ACTIVE);
        assertThat(totalActivePurchasedQty).isNotNull().isEqualTo(newBuyerCreatedCount.get());
        // Định luật Bảo toàn Tồn kho: tồn kho còn lại + tổng số lượng ở các đơn còn hiệu lực luôn bằng đúng 10
        assertThat(finalStock + totalActivePurchasedQty).isEqualTo(initialTotalStock);

        List<Long> allOrderIds = jdbcTemplate.queryForList(
                "SELECT id FROM orders WHERE customer_id BETWEEN ? AND ?",
                Long.class,
                BUYER_ID_MIN,
                BUYER_ID_MAX);
        // 5 đơn tạo sẵn (5 CREATED + 5 CANCELLED) + các đơn mới thành công (newBuyerCreatedCount CREATED)
        long expectedAuditCount = (preCreatedOrdersCount * 2L) + newBuyerCreatedCount.get();
        awaitAuditLogsForOrders(allOrderIds, expectedAuditCount);
    }

    @Test
    @DisplayName("CONC-TC-04: 50 concurrent buyers with PESSIMISTIC_LOCK and 20 with OPTIMISTIC_LOCK on isolated Testcontainers MySQL")
    void flashSaleStrategies_pessimistic50AndOptimistic20_shouldPreserveStockInvariantsOnTestcontainers()
            throws Exception {
        // 1. PESSIMISTIC_LOCK: 50 luồng mua sản phẩm stock = 5
        final int pessimisticBuyers = 50;
        final int initialStock = 5;
        Product pessimisticProduct = seedProduct(
                TEST_SKU_PREFIX + "PESS-04", "Pessimistic Lock Server", "2500.00", initialStock);
        PlaceOrderRequest pessimisticRequest = new PlaceOrderRequest(
                List.of(new OrderItemRequest(pessimisticProduct.getId(), 1)));

        ExecutorService pessimisticExecutor = Executors.newFixedThreadPool(pessimisticBuyers);
        CountDownLatch pReady = new CountDownLatch(pessimisticBuyers);
        CountDownLatch pStart = new CountDownLatch(1);
        CountDownLatch pDone = new CountDownLatch(pessimisticBuyers);

        AtomicInteger pSuccess = new AtomicInteger();
        AtomicInteger pInsufficient = new AtomicInteger();
        ConcurrentLinkedQueue<Long> pOrderIds = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<String> pUnexpected = new ConcurrentLinkedQueue<>();

        try {
            for (int i = 0; i < pessimisticBuyers; i++) {
                final long customerId = 600_700L + i;
                pessimisticExecutor.execute(() -> {
                    pReady.countDown();
                    try {
                        if (!pStart.await(15, TimeUnit.SECONDS)) {
                            pUnexpected.add("pessimistic customerId=" + customerId + " startLatch timeout");
                            return;
                        }
                        OrderResponse response = orderService.placeOrder(
                                pessimisticRequest,
                                customerId,
                                "Pessimistic Buyer " + customerId,
                                StockDeductionStrategy.PESSIMISTIC_LOCK);
                        pSuccess.incrementAndGet();
                        pOrderIds.add(response.id());
                    } catch (BusinessException ex) {
                        if (ex.getErrorCode() == ErrorCode.INSUFFICIENT_STOCK) {
                            pInsufficient.incrementAndGet();
                        } else {
                            pUnexpected.add("pessimistic customerId=" + customerId + " code=" + ex.getErrorCode());
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        pUnexpected.add("pessimistic customerId=" + customerId + " interrupted");
                    } catch (Exception ex) {
                        pUnexpected.add("pessimistic customerId=" + customerId + " error="
                                + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                    } finally {
                        pDone.countDown();
                    }
                });
            }

            assertThat(pReady.await(15, TimeUnit.SECONDS)).isTrue();
            pStart.countDown();
            assertThat(pDone.await(45, TimeUnit.SECONDS)).isTrue();
        } finally {
            shutdownExecutor(pessimisticExecutor);
        }

        assertThat(pUnexpected).isEmpty();
        assertThat(pSuccess.get()).isEqualTo(initialStock);
        assertThat(pInsufficient.get()).isEqualTo(pessimisticBuyers - initialStock);

        Product reloadedPessimistic = productRepository.findById(pessimisticProduct.getId()).orElseThrow();
        assertThat(reloadedPessimistic.getStock()).isZero();
        assertThat(reloadedPessimistic.getStatus()).isEqualTo(ProductStatus.OUT_OF_STOCK);
        awaitAuditLogsForOrders(new ArrayList<>(pOrderIds), initialStock);

        // 2. OPTIMISTIC_LOCK: 20 luồng mua sản phẩm stock = 5
        final int optimisticBuyers = 20;
        Product optimisticProduct = seedProduct(
                TEST_SKU_PREFIX + "OPT-04", "Optimistic Lock Router", "750.00", initialStock);
        long initialVersion = optimisticProduct.getVersion();
        PlaceOrderRequest optimisticRequest = new PlaceOrderRequest(
                List.of(new OrderItemRequest(optimisticProduct.getId(), 1)));

        ExecutorService optimisticExecutor = Executors.newFixedThreadPool(optimisticBuyers);
        CountDownLatch oReady = new CountDownLatch(optimisticBuyers);
        CountDownLatch oStart = new CountDownLatch(1);
        CountDownLatch oDone = new CountDownLatch(optimisticBuyers);

        AtomicInteger oSuccess = new AtomicInteger();
        AtomicInteger oExpectedConflicts = new AtomicInteger();
        ConcurrentLinkedQueue<Long> oOrderIds = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<String> oUnexpected = new ConcurrentLinkedQueue<>();

        try {
            for (int i = 0; i < optimisticBuyers; i++) {
                final long customerId = 600_800L + i;
                optimisticExecutor.execute(() -> {
                    oReady.countDown();
                    try {
                        if (!oStart.await(15, TimeUnit.SECONDS)) {
                            oUnexpected.add("optimistic customerId=" + customerId + " startLatch timeout");
                            return;
                        }
                        OrderResponse response = orderService.placeOrder(
                                optimisticRequest,
                                customerId,
                                "Optimistic Buyer " + customerId,
                                StockDeductionStrategy.OPTIMISTIC_LOCK);
                        oSuccess.incrementAndGet();
                        oOrderIds.add(response.id());
                    } catch (BusinessException ex) {
                        if (ex.getErrorCode() == ErrorCode.INSUFFICIENT_STOCK
                                || ex.getErrorCode() == ErrorCode.CONCURRENT_MODIFICATION) {
                            oExpectedConflicts.incrementAndGet();
                        } else {
                            oUnexpected.add("optimistic customerId=" + customerId + " code=" + ex.getErrorCode());
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        oUnexpected.add("optimistic customerId=" + customerId + " interrupted");
                    } catch (Exception ex) {
                        oUnexpected.add("optimistic customerId=" + customerId + " leaked="
                                + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                    } finally {
                        oDone.countDown();
                    }
                });
            }

            assertThat(oReady.await(15, TimeUnit.SECONDS)).isTrue();
            oStart.countDown();
            assertThat(oDone.await(45, TimeUnit.SECONDS)).isTrue();
        } finally {
            shutdownExecutor(optimisticExecutor);
        }

        // Tuyệt đối không rò rỉ ObjectOptimisticLockingFailureException thô ra ngoài Service
        assertThat(oUnexpected).isEmpty();
        assertThat(oSuccess.get() + oExpectedConflicts.get()).isEqualTo(optimisticBuyers);
        assertThat(oSuccess.get()).isGreaterThan(0).isLessThanOrEqualTo(initialStock);

        Product reloadedOptimistic = productRepository.findById(optimisticProduct.getId()).orElseThrow();
        assertThat(reloadedOptimistic.getStock()).isGreaterThanOrEqualTo(0);
        assertThat(reloadedOptimistic.getStock() + oSuccess.get()).isEqualTo(initialStock);
        assertThat(reloadedOptimistic.getVersion()).isEqualTo(initialVersion + oSuccess.get());
        awaitAuditLogsForOrders(new ArrayList<>(oOrderIds), oSuccess.get());
    }

    private PortalUserDetails customerPrincipal(long userId, String username) {
        return new PortalUserDetails(
                userId,
                username,
                "",
                "Buyer " + userId,
                UserStatus.ACTIVE,
                List.of(Role.ROLE_CUSTOMER));
    }

    private Product seedProduct(String sku, String name, String price, int stock) {
        return productRepository.saveAndFlush(Product.builder()
                .sku(sku)
                .name(name)
                .category("FLASH_SALE")
                .price(new BigDecimal(price))
                .stock(stock)
                .status(ProductStatus.ACTIVE)
                .build());
    }

    private void awaitAuditLogsForOrders(List<Long> orderIds, long expectedMinimumCount) {
        if (orderIds == null || orderIds.isEmpty()) {
            assertThat(expectedMinimumCount).isZero();
            return;
        }
        long deadlineNanos = System.nanoTime() + ASYNC_AUDIT_TIMEOUT.toNanos();
        Query query = Query.query(Criteria.where("orderId").in(orderIds));
        long count = mongoTemplate.count(query, OrderAuditLog.class);
        // Phép trừ có dấu an toàn wrap-around 64-bit và thoát sớm nếu thread bị ngắt để tránh busy-spin
        while (count < expectedMinimumCount && System.nanoTime() - deadlineNanos < 0L) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            LockSupport.parkNanos(Duration.ofMillis(25).toNanos());
            count = mongoTemplate.count(query, OrderAuditLog.class);
        }
        assertThat(count)
                .as("Expected at least %d MongoDB audit logs across %d orders", expectedMinimumCount, orderIds.size())
                .isGreaterThanOrEqualTo(expectedMinimumCount);
    }

    private static void shutdownExecutor(ExecutorService executor) {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(15, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void cleanupTestData() {
        List<Long> orderIds = jdbcTemplate.queryForList(
                "SELECT id FROM orders WHERE customer_id BETWEEN ? AND ?",
                Long.class,
                BUYER_ID_MIN,
                BUYER_ID_MAX);
        if (!orderIds.isEmpty()) {
            mongoTemplate.remove(Query.query(Criteria.where("orderId").in(orderIds)), OrderAuditLog.class);
            jdbcTemplate.update("DELETE FROM orders WHERE customer_id BETWEEN ? AND ?", BUYER_ID_MIN, BUYER_ID_MAX);
        }

        Set<String> idempotencyKeys = redisTemplate.keys("portal:order:idempotency:600*");
        if (idempotencyKeys != null && !idempotencyKeys.isEmpty()) {
            redisTemplate.delete(idempotencyKeys);
        }
        // RateLimitAspect dùng InMemoryRateLimitStore trong RAM JVM nên phải clear() để tránh 429 giữa các test
        inMemoryRateLimitStore.clear();

        List<Long> productIds = jdbcTemplate.queryForList(
                "SELECT id FROM products WHERE sku LIKE ?",
                Long.class,
                TEST_SKU_PREFIX + "%");
        for (Long productId : productIds) {
            redisTemplate.delete(List.of(
                    RedisKeys.productCacheKey(productId),
                    RedisKeys.productNullCacheKey(productId)));
        }

        jdbcTemplate.update("DELETE FROM products WHERE sku LIKE ?", TEST_SKU_PREFIX + "%");
    }
}
