package com.enterprise.portal.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.OrderItemRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.service.OrderIdempotencyService;
import com.enterprise.portal.util.RedisKeys;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

/**
 * Profiling and high-concurrency stress tests verifying HikariCP tuning against MySQL {@code wait_timeout},
 * zero-overselling / zero-deadlock load behavior with p95/p99 latency telemetry, and MySQL slow-query digests.
 */
@SpringBootTest
@AutoConfigureMockMvc
class OrderLoadTestAndProfilingTest {

    private static final Logger log = LoggerFactory.getLogger(OrderLoadTestAndProfilingTest.class);
    private static final String TEST_USERNAME_PREFIX = "prof_it_";
    private static final String TEST_SKU_PREFIX = "PROF-IT-";
    private static final String TEST_PASSWORD = "PortalProf#2026";
    private static final long STRESS_CUSTOMER_ID_BASE = 950_000L;

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final DataSource dataSource;
    private final OrderIdempotencyService orderIdempotencyService;
    private final MysqlSlowQueryDiagnosticsRepository slowQueryDiagnosticsRepository;
    private final ProductRepository productRepository;
    private final StringRedisTemplate redisTemplate;
    private final MongoTemplate mongoTemplate;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    OrderLoadTestAndProfilingTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            DataSource dataSource,
            OrderIdempotencyService orderIdempotencyService,
            MysqlSlowQueryDiagnosticsRepository slowQueryDiagnosticsRepository,
            ProductRepository productRepository,
            StringRedisTemplate redisTemplate,
            MongoTemplate mongoTemplate,
            JdbcTemplate jdbcTemplate) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.dataSource = dataSource;
        this.orderIdempotencyService = orderIdempotencyService;
        this.slowQueryDiagnosticsRepository = slowQueryDiagnosticsRepository;
        this.productRepository = productRepository;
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
    void hikariCpConfig_shouldBeTunedBelowMysqlWaitTimeoutAndExposePoolHealthIndicator() throws Exception {
        assertThat(dataSource).isInstanceOf(HikariDataSource.class);
        HikariDataSource hikari = (HikariDataSource) dataSource;

        long waitTimeoutSeconds = slowQueryDiagnosticsRepository.readWaitTimeoutSeconds();
        assertThat(waitTimeoutSeconds).isGreaterThan(0L);

        assertThat(hikari.getMaximumPoolSize()).isEqualTo(10);
        assertThat(hikari.getMinimumIdle()).isEqualTo(10);
        assertThat(hikari.getConnectionTimeout()).isLessThanOrEqualTo(5_000L);
        assertThat(hikari.getLeakDetectionThreshold()).isGreaterThanOrEqualTo(5_000L);
        assertThat(hikari.getKeepaliveTime())
                .isGreaterThan(0L)
                .isLessThan(hikari.getMaxLifetime());
        assertThat(hikari.getMaxLifetime())
                .isGreaterThan(0L)
                .isLessThan(waitTimeoutSeconds * 1_000L);
        assertThat(hikari.getDataSourceProperties().getProperty("cachePrepStmts")).isEqualTo("true");
        assertThat(hikari.getDataSourceProperties().getProperty("useServerPrepStmts")).isEqualTo("true");

        String adminUser = TEST_USERNAME_PREFIX + "hikari_admin";
        registerUserWithRole(adminUser, TEST_PASSWORD, "Profiling Admin", Role.ROLE_ADMIN);
        String adminJwt = loginViaApi(adminUser, TEST_PASSWORD);

        mockMvc.perform(get("/actuator/health")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.components.hikariPool.status").value("UP"))
                .andExpect(jsonPath("$.components.hikariPool.details.activeConnections").isNumber())
                .andExpect(jsonPath("$.components.hikariPool.details.maxPoolSize").value(10))
                .andExpect(jsonPath("$.components.hikariPool.details.threadsAwaitingConnection").value(0));
    }

    @Test
    void latencyStats_shouldComputeExactPercentilesWithoutMutatingInput() {
        List<Long> samples = new ArrayList<>(100);
        for (int ms = 1; ms <= 100; ms++) {
            samples.add(ms * 1_000_000L);
        }
        Collections.shuffle(samples, new Random(2026L));
        List<Long> originalSnapshot = List.copyOf(samples);

        LatencyStats stats = LatencyStats.fromNanos(samples);

        assertThat(samples).containsExactlyElementsOf(originalSnapshot);
        assertThat(stats.count()).isEqualTo(100);
        assertThat(stats.minMs()).isEqualTo(1.0);
        assertThat(stats.avgMs()).isEqualTo(50.5);
        assertThat(stats.p50Ms()).isEqualTo(50.0);
        assertThat(stats.p95Ms()).isEqualTo(95.0);
        assertThat(stats.p99Ms()).isEqualTo(99.0);
        assertThat(stats.maxMs()).isEqualTo(100.0);

        LatencyStats single = LatencyStats.fromNanos(List.of(1_234_567L));
        assertThat(single.count()).isEqualTo(1);
        assertThat(single.minMs()).isEqualTo(1.23);
        assertThat(single.avgMs()).isEqualTo(1.23);
        assertThat(single.p50Ms()).isEqualTo(1.23);
        assertThat(single.p95Ms()).isEqualTo(1.23);
        assertThat(single.p99Ms()).isEqualTo(1.23);
        assertThat(single.maxMs()).isEqualTo(1.23);

        assertThatThrownBy(() -> LatencyStats.fromNanos(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LatencyStats.fromNanos(List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        List<Long> withNull = new ArrayList<>();
        withNull.add(1_000_000L);
        withNull.add(null);
        assertThatThrownBy(() -> LatencyStats.fromNanos(withNull))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LatencyStats.fromNanos(List.of(1_000_000L, -5L)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void concurrentOrderLoadTest_shouldMaintainZeroOversellingZeroDeadlockAndHealthyLatency() throws Exception {
        final int totalThreads = 40;
        final int initialStock = 8;

        Product productA = seedProduct(
                TEST_SKU_PREFIX + "STRESS-A",
                "Stress Test Laptop A",
                "LAPTOP",
                "1000.00",
                initialStock,
                ProductStatus.ACTIVE);
        Product productB = seedProduct(
                TEST_SKU_PREFIX + "STRESS-B",
                "Stress Test Laptop B",
                "LAPTOP",
                "1500.00",
                initialStock,
                ProductStatus.ACTIVE);

        ExecutorService executor = Executors.newFixedThreadPool(totalThreads);
        CountDownLatch readyLatch = new CountDownLatch(totalThreads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(totalThreads);

        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger insufficientStockCount = new AtomicInteger();
        ConcurrentLinkedQueue<Long> latenciesNanos = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Throwable> unexpectedErrors = new ConcurrentLinkedQueue<>();

        try {
            for (int i = 0; i < totalThreads; i++) {
                final int workerIndex = i;
                executor.execute(() -> {
                    readyLatch.countDown();
                    try {
                        if (!startLatch.await(5L, TimeUnit.SECONDS)) {
                            unexpectedErrors.add(new IllegalStateException("Worker start barrier timed out"));
                            return;
                        }
                        // Đảo ngược thứ tự cặp sản phẩm để kiểm chứng Lock Ordering (TreeMap) triệt tiêu Deadlock
                        List<OrderItemRequest> items = (workerIndex % 2 == 0)
                                ? List.of(
                                        new OrderItemRequest(productA.getId(), 1),
                                        new OrderItemRequest(productB.getId(), 1))
                                : List.of(
                                        new OrderItemRequest(productB.getId(), 1),
                                        new OrderItemRequest(productA.getId(), 1));
                        PlaceOrderRequest request = new PlaceOrderRequest(items);
                        long customerId = STRESS_CUSTOMER_ID_BASE + workerIndex;
                        String idempotencyKey = "prof-load-" + workerIndex;

                        long startedAt = System.nanoTime();
                        try {
                            orderIdempotencyService.placeOrderIdempotently(
                                    idempotencyKey,
                                    request,
                                    customerId,
                                    "Load User " + workerIndex);
                            successCount.incrementAndGet();
                        } catch (BusinessException ex) {
                            if (ex.getErrorCode() == ErrorCode.INSUFFICIENT_STOCK) {
                                insufficientStockCount.incrementAndGet();
                            } else {
                                unexpectedErrors.add(ex);
                            }
                        } catch (RuntimeException ex) {
                            unexpectedErrors.add(ex);
                        } finally {
                            latenciesNanos.add(Math.max(0L, System.nanoTime() - startedAt));
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        unexpectedErrors.add(ex);
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            assertThat(readyLatch.await(5L, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();
            assertThat(doneLatch.await(30L, TimeUnit.SECONDS)).isTrue();
        } finally {
            executor.shutdownNow();
            try {
                executor.awaitTermination(5L, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }

        assertThat(unexpectedErrors).isEmpty();
        assertThat(successCount.get()).isEqualTo(initialStock);
        assertThat(insufficientStockCount.get()).isEqualTo(totalThreads - initialStock);

        Product finalA = productRepository.findById(productA.getId()).orElseThrow();
        Product finalB = productRepository.findById(productB.getId()).orElseThrow();
        assertThat(finalA.getStock()).isZero();
        assertThat(finalA.getStatus()).isEqualTo(ProductStatus.OUT_OF_STOCK);
        assertThat(finalB.getStock()).isZero();
        assertThat(finalB.getStatus()).isEqualTo(ProductStatus.OUT_OF_STOCK);

        LatencyStats stats = LatencyStats.fromNanos(new ArrayList<>(latenciesNanos));
        log.info("Stress test telemetry (40 threads): min={}ms, p50={}ms, p95={}ms, p99={}ms, max={}ms, avg={}ms",
                stats.minMs(), stats.p50Ms(), stats.p95Ms(), stats.p99Ms(), stats.maxMs(), stats.avgMs());
        assertThat(stats.count()).isEqualTo(totalThreads);
        assertThat(stats.p95Ms()).isGreaterThan(0.0);
        assertThat(stats.p99Ms()).isGreaterThanOrEqualTo(stats.p95Ms());

        HikariDataSource hikari = (HikariDataSource) dataSource;
        assertThat(hikari.getHikariPoolMXBean().getActiveConnections()).isZero();

        // Đợi các tác vụ async MongoOrderAuditWriter ghi xong đủ 8 audit log trước khi tearDown() dọn sạch MongoDB
        awaitStressAuditLogs(initialStock);
    }

    @Test
    void mysqlPerformanceSchema_shouldExposeTopSlowQueryDigestsAndValidateLimits() {
        List<SlowQueryDigestRow> digests = slowQueryDiagnosticsRepository.findTopSlowDigests("order_portal_db", 5);
        assertThat(digests).isNotEmpty();

        double previousAvg = Double.MAX_VALUE;
        for (SlowQueryDigestRow row : digests) {
            assertThat(row.schemaName()).isEqualTo("order_portal_db");
            assertThat(row.digestText()).isNotBlank();
            assertThat(row.executionCount()).isGreaterThan(0L);
            assertThat(row.avgLatencyMs()).isGreaterThanOrEqualTo(0.0);
            assertThat(row.maxLatencyMs()).isGreaterThanOrEqualTo(row.avgLatencyMs());
            assertThat(row.avgLatencyMs()).isLessThanOrEqualTo(previousAvg);
            previousAvg = row.avgLatencyMs();
        }

        assertThat(slowQueryDiagnosticsRepository.readWaitTimeoutSeconds()).isGreaterThan(0L);
        assertThat(slowQueryDiagnosticsRepository.isSlowQueryLogEnabled()).isTrue();

        // Bean @Repository được Spring PersistenceExceptionTranslationPostProcessor bọc IllegalArgumentException thành InvalidDataAccessApiUsageException
        assertThatThrownBy(() -> slowQueryDiagnosticsRepository.findTopSlowDigests(" ", 5))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> slowQueryDiagnosticsRepository.findTopSlowDigests("order_portal_db", 0))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> slowQueryDiagnosticsRepository.findTopSlowDigests(
                "order_portal_db", MysqlSlowQueryDiagnosticsRepository.MAX_DIGEST_LIMIT + 1))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class);

        // Xác nhận lớp gốc trực tiếp (không qua proxy) ném đúng IllegalArgumentException
        MysqlSlowQueryDiagnosticsRepository directRepository = new MysqlSlowQueryDiagnosticsRepository(jdbcTemplate);
        assertThatThrownBy(() -> directRepository.findTopSlowDigests(" ", 5))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void hikariPoolHealthIndicator_shouldReportUpDegradedAndDownStates() {
        assertThatThrownBy(() -> new HikariPoolHealthIndicator(null))
                .isInstanceOf(NullPointerException.class);

        DataSource nonHikari = mock(DataSource.class);
        assertThat(new HikariPoolHealthIndicator(nonHikari).health().getStatus()).isEqualTo(Status.UNKNOWN);

        HikariDataSource mockHikari = mock(HikariDataSource.class);
        HikariPoolMXBean mockMxBean = mock(HikariPoolMXBean.class);
        when(mockHikari.getPoolName()).thenReturn("OrderPortalHikariPool");
        when(mockHikari.getMaximumPoolSize()).thenReturn(10);

        // Chưa khởi tạo lazy pool -> UP kèm initialized=false
        when(mockHikari.isClosed()).thenReturn(false);
        when(mockHikari.getHikariPoolMXBean()).thenReturn(null);
        Health uninitHealth = new HikariPoolHealthIndicator(mockHikari).health();
        assertThat(uninitHealth.getStatus()).isEqualTo(Status.UP);
        assertThat(uninitHealth.getDetails().get("initialized")).isEqualTo(false);

        // Trạng thái khỏe: 2/10 active, 0 awaiting -> UP đủ 7 detail
        when(mockHikari.getHikariPoolMXBean()).thenReturn(mockMxBean);
        when(mockMxBean.getActiveConnections()).thenReturn(2);
        when(mockMxBean.getIdleConnections()).thenReturn(8);
        when(mockMxBean.getTotalConnections()).thenReturn(10);
        when(mockMxBean.getThreadsAwaitingConnection()).thenReturn(0);
        Health upHealth = new HikariPoolHealthIndicator(mockHikari).health();
        assertThat(upHealth.getStatus()).isEqualTo(Status.UP);
        assertThat(upHealth.getDetails()).containsKeys(
                "poolName",
                "activeConnections",
                "idleConnections",
                "totalConnections",
                "threadsAwaitingConnection",
                "maxPoolSize",
                "poolUtilizationPercent");

        // Chạm ngưỡng 90% active -> DEGRADED
        when(mockMxBean.getActiveConnections()).thenReturn(9);
        when(mockMxBean.getIdleConnections()).thenReturn(1);
        Health highUtilHealth = new HikariPoolHealthIndicator(mockHikari).health();
        assertThat(highUtilHealth.getStatus().getCode()).isEqualTo(HikariPoolHealthIndicator.STATUS_DEGRADED);

        // Active thấp nhưng có luồng đang phải xếp hàng chờ kết nối -> DEGRADED
        when(mockMxBean.getActiveConnections()).thenReturn(3);
        when(mockMxBean.getThreadsAwaitingConnection()).thenReturn(1);
        Health awaitingHealth = new HikariPoolHealthIndicator(mockHikari).health();
        assertThat(awaitingHealth.getStatus().getCode()).isEqualTo(HikariPoolHealthIndicator.STATUS_DEGRADED);

        // Pool đã đóng -> DOWN
        when(mockHikari.isClosed()).thenReturn(true);
        assertThat(new HikariPoolHealthIndicator(mockHikari).health().getStatus()).isEqualTo(Status.DOWN);
    }

    private void awaitStressAuditLogs(int expectedCount) throws InterruptedException {
        List<Long> loadOrderIds = jdbcTemplate.queryForList(
                "SELECT id FROM orders WHERE customer_id >= ?",
                Long.class,
                STRESS_CUSTOMER_ID_BASE);
        assertThat(loadOrderIds).hasSize(expectedCount);

        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        long latestCount = 0L;
        while (System.nanoTime() - deadlineNanos < 0L) {
            latestCount = mongoTemplate.count(
                    Query.query(Criteria.where("orderId").in(loadOrderIds)),
                    OrderAuditLog.class);
            if (latestCount >= expectedCount) {
                break;
            }
            Thread.sleep(50L);
        }
        assertThat(latestCount).isEqualTo(expectedCount);
    }

    private void registerUserWithRole(String username, String password, String fullName, String extraRole)
            throws Exception {
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new RegisterRequest(username, password, fullName))))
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
    }

    private String loginViaApi(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(username, password))))
                .andExpect(status().isOk())
                .andReturn();
        String token = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data")
                .path("accessToken")
                .asString();
        assertThat(token).isNotBlank();
        return token;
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

        // Dọn đơn hàng từ các customerId giả lập trong stress test (>= 950_000L)
        List<Long> loadOrderIds = jdbcTemplate.queryForList(
                "SELECT id FROM orders WHERE customer_id >= ?",
                Long.class,
                STRESS_CUSTOMER_ID_BASE);
        if (!loadOrderIds.isEmpty()) {
            mongoTemplate.remove(Query.query(Criteria.where("orderId").in(loadOrderIds)), OrderAuditLog.class);
            jdbcTemplate.update("DELETE FROM orders WHERE customer_id >= ?", STRESS_CUSTOMER_ID_BASE);
        }
        Set<String> loadIdempKeys = redisTemplate.keys("portal:order:idempotency:95*");
        if (loadIdempKeys != null && !loadIdempKeys.isEmpty()) {
            redisTemplate.delete(loadIdempKeys);
        }

        List<Long> productIds = jdbcTemplate.queryForList(
                "SELECT id FROM products WHERE sku LIKE ?",
                Long.class,
                TEST_SKU_PREFIX + "%");
        for (Long productId : productIds) {
            redisTemplate.delete(List.of(
                    RedisKeys.productCacheKey(productId),
                    RedisKeys.productNullCacheKey(productId)));
        }

        jdbcTemplate.update(
                "DELETE ur FROM user_roles ur JOIN users u ON ur.user_id = u.id WHERE u.username LIKE ?",
                TEST_USERNAME_PREFIX + "%");
        jdbcTemplate.update("DELETE FROM users WHERE username LIKE ?", TEST_USERNAME_PREFIX + "%");
        jdbcTemplate.update("DELETE FROM products WHERE sku LIKE ?", TEST_SKU_PREFIX + "%");
    }
}
