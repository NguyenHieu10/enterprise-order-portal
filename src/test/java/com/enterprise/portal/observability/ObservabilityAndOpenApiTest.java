package com.enterprise.portal.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.config.OpenApiConfig;
import com.enterprise.portal.dto.request.CancelOrderRequest;
import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.OrderItemRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.service.OrderIdempotencyService;
import com.enterprise.portal.util.RedisKeys;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Integration and unit tests verifying SpringDoc OpenAPI 3 documentation,
 * Actuator probe/RBAC security isolation, custom {@link OrderAsyncPoolHealthIndicator},
 * and Micrometer {@link PortalBusinessMetrics}.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ObservabilityAndOpenApiTest {

    private static final String TEST_USERNAME_PREFIX = "obs_it_";
    private static final String TEST_SKU_PREFIX = "OBS-IT-";
    private static final String TEST_PASSWORD = "PortalObs#2026";
    private static final String OPENAPI_V1_DOCS_PATH = "/v3/api-docs/portal-api-v1";

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final ProductRepository productRepository;
    private final StringRedisTemplate redisTemplate;
    private final MongoTemplate mongoTemplate;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    ObservabilityAndOpenApiTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            ProductRepository productRepository,
            StringRedisTemplate redisTemplate,
            MongoTemplate mongoTemplate,
            JdbcTemplate jdbcTemplate) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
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
    void openApiDocs_shouldExposePortalMetadataBearerAuthAndOnlyApiV1Paths() throws Exception {
        MvcResult docsResult = mockMvc.perform(get(OPENAPI_V1_DOCS_PATH))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.info.title").value("Enterprise Order Portal API"))
                .andExpect(jsonPath("$.info.version").value("v1"))
                .andExpect(jsonPath("$.servers[0].url").value("/"))
                .andExpect(jsonPath("$.components.securitySchemes." + OpenApiConfig.BEARER_AUTH_SCHEME + ".type")
                        .value("http"))
                .andExpect(jsonPath("$.components.securitySchemes." + OpenApiConfig.BEARER_AUTH_SCHEME + ".scheme")
                        .value("bearer"))
                .andExpect(jsonPath("$.components.securitySchemes." + OpenApiConfig.BEARER_AUTH_SCHEME + ".bearerFormat")
                        .value("JWT"))
                .andReturn();

        JsonNode root = objectMapper.readTree(docsResult.getResponse().getContentAsString());
        JsonNode paths = root.path("paths");
        assertThat(paths.has("/api/v1/auth/login")).isTrue();
        assertThat(paths.has("/api/v1/products")).isTrue();
        assertThat(paths.has("/api/v1/orders")).isTrue();
        assertThat(paths.has("/admin/dashboard")).isFalse();
        assertThat(paths.has("/admin/session-token")).isFalse();
        assertThat(paths.has("/actuator/health")).isFalse();

        mockMvc.perform(get("/swagger-ui/index.html"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML));
    }

    @Test
    void openApiSpec_shouldMarkPublicAuthEndpointsWithoutBearerRequirementAndGroupTags() throws Exception {
        MvcResult docsResult = mockMvc.perform(get(OPENAPI_V1_DOCS_PATH))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(docsResult.getResponse().getContentAsString());
        JsonNode paths = root.path("paths");

        for (String publicAuthPath : List.of("/api/v1/auth/register", "/api/v1/auth/login", "/api/v1/auth/refresh")) {
            JsonNode securityNode = paths.path(publicAuthPath).path("post").path("security");
            assertThat(securityNode.isArray())
                    .as("Public endpoint %s must declare empty security override", publicAuthPath)
                    .isTrue();
            assertThat(securityNode.size()).isZero();
        }

        Set<String> tags = new HashSet<>();
        for (JsonNode tagNode : root.path("tags")) {
            tags.add(tagNode.path("name").asString());
        }
        assertThat(tags).contains(
                "Authentication",
                "Products",
                "Orders",
                "Product Specifications",
                "Order Audit");
    }

    @Test
    void actuatorHealthProbes_shouldBePublicAndHideComponentDetailsFromAnonymous() throws Exception {
        for (String probePath : List.of(
                "/actuator/health",
                "/actuator/health/liveness",
                "/actuator/health/readiness")) {
            MvcResult result = mockMvc.perform(get(probePath))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"))
                    .andReturn();
            JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
            assertThat(body.has("components"))
                    .as("Anonymous probe %s must not leak component internals", probePath)
                    .isFalse();
        }
    }

    @Test
    void actuatorMetricsAndDetails_shouldEnforceStatelessAdminRbacAndDenySensitiveEndpoints() throws Exception {
        String customerUser = TEST_USERNAME_PREFIX + "customer";
        String staffUser = TEST_USERNAME_PREFIX + "staff";
        String adminUser = TEST_USERNAME_PREFIX + "admin";
        registerUserWithRole(customerUser, TEST_PASSWORD, "Obs Customer", null);
        registerUserWithRole(staffUser, TEST_PASSWORD, "Obs Staff", Role.ROLE_STAFF);
        registerUserWithRole(adminUser, TEST_PASSWORD, "Obs Admin", Role.ROLE_ADMIN);

        // Chưa đăng nhập gọi /actuator/metrics -> 401 JSON Stateless (tuyệt đối không 302 sang /admin/login)
        MvcResult unauthResult = mockMvc.perform(get("/actuator/metrics"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andReturn();
        assertThat(unauthResult.getRequest().getSession(false)).isNull();

        String customerJwt = loginViaApi(customerUser, TEST_PASSWORD);
        mockMvc.perform(get("/actuator/metrics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerJwt))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        String staffJwt = loginViaApi(staffUser, TEST_PASSWORD);
        mockMvc.perform(get("/actuator/metrics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + staffJwt))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        String adminJwt = loginViaApi(adminUser, TEST_PASSWORD);
        mockMvc.perform(get("/actuator/health")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components.orderAsyncPool.status").value("UP"))
                .andExpect(jsonPath("$.components.orderAsyncPool.details.activeThreads").isNumber())
                .andExpect(jsonPath("$.components.orderAsyncPool.details.queueSize").isNumber())
                .andExpect(jsonPath("$.components.orderAsyncPool.details.maxPoolSize").isNumber());

        mockMvc.perform(get("/actuator/info")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.app.name").value("Enterprise Order Portal"));

        mockMvc.perform(get("/actuator/metrics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.names", hasItem("jvm.memory.used")))
                .andExpect(jsonPath("$.names", hasItem("hikaricp.connections.active")));

        // Các endpoint nhạy cảm phải bị chặn cứng 403 bởi denyAll() kể cả với ROLE_ADMIN
        for (String sensitivePath : List.of("/actuator/env", "/actuator/beans", "/actuator/heapdump")) {
            mockMvc.perform(get(sensitivePath)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void customBusinessMetrics_shouldRecordOrderLifecycleCountersAndAsyncPoolGauges() throws Exception {
        String adminUser = TEST_USERNAME_PREFIX + "metrics_admin";
        String customerUser = TEST_USERNAME_PREFIX + "metrics_customer";
        registerUserWithRole(adminUser, TEST_PASSWORD, "Metrics Admin", Role.ROLE_ADMIN);
        registerUserWithRole(customerUser, TEST_PASSWORD, "Metrics Customer", null);

        Product product = seedProduct(
                TEST_SKU_PREFIX + "METRIC-01",
                "Observability Test Laptop",
                "LAPTOP",
                "1200.00",
                10,
                ProductStatus.ACTIVE);

        String adminJwt = loginViaApi(adminUser, TEST_PASSWORD);
        String customerJwt = loginViaApi(customerUser, TEST_PASSWORD);

        double placedBefore = readMetricValue(adminJwt, PortalBusinessMetrics.METRIC_ORDERS_PLACED);
        double cancelledBefore = readMetricValue(adminJwt, PortalBusinessMetrics.METRIC_ORDERS_CANCELLED);

        // Đơn thất bại (rollback vì vượt tồn kho) tuyệt đối không được tăng Counter AFTER_COMMIT
        PlaceOrderRequest oversellRequest = new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 999)));
        mockMvc.perform(post("/api/v1/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerJwt)
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, "obs-it-fail-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(oversellRequest)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_STOCK"));
        assertThat(readMetricValue(adminJwt, PortalBusinessMetrics.METRIC_ORDERS_PLACED)).isEqualTo(placedBefore);

        PlaceOrderRequest orderRequest = new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 1)));
        MvcResult placeResult = mockMvc.perform(post("/api/v1/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerJwt)
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, "obs-it-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(orderRequest)))
                .andExpect(status().isCreated())
                .andReturn();
        Long orderId = objectMapper.readTree(placeResult.getResponse().getContentAsString())
                .path("data")
                .path("id")
                .asLong();

        mockMvc.perform(post("/api/v1/orders/{id}/cancel", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CancelOrderRequest("Metrics verification cancel"))))
                .andExpect(status().isOk());

        double placedAfter = readMetricValue(adminJwt, PortalBusinessMetrics.METRIC_ORDERS_PLACED);
        double cancelledAfter = readMetricValue(adminJwt, PortalBusinessMetrics.METRIC_ORDERS_CANCELLED);
        double queueSize = readMetricValue(adminJwt, PortalBusinessMetrics.METRIC_ASYNC_QUEUE_SIZE);
        double activeThreads = readMetricValue(adminJwt, PortalBusinessMetrics.METRIC_ASYNC_ACTIVE_THREADS);

        assertThat(placedAfter).isEqualTo(placedBefore + 1.0);
        assertThat(cancelledAfter).isEqualTo(cancelledBefore + 1.0);
        assertThat(queueSize).isGreaterThanOrEqualTo(0.0);
        assertThat(activeThreads).isGreaterThanOrEqualTo(0.0);
    }

    @Test
    void orderAsyncPoolHealthIndicator_shouldReportUpDegradedAndDownStates() throws Exception {
        assertThatThrownBy(() -> new OrderAsyncPoolHealthIndicator(null))
                .isInstanceOf(NullPointerException.class);

        ExecutorService wrappedExecutor = Executors.newSingleThreadExecutor();
        try {
            Health unknownHealth = new OrderAsyncPoolHealthIndicator(wrappedExecutor).health();
            assertThat(unknownHealth.getStatus()).isEqualTo(Status.UNKNOWN);
        } finally {
            wrappedExecutor.shutdownNow();
            try {
                wrappedExecutor.awaitTermination(3L, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }

        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(10));
        CountDownLatch blockerStarted = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);

        try {
            OrderAsyncPoolHealthIndicator indicator = new OrderAsyncPoolHealthIndicator(pool);

            Health idleHealth = indicator.health();
            assertThat(idleHealth.getStatus()).isEqualTo(Status.UP);
            assertThat(idleHealth.getDetails()).containsKeys(
                    "activeThreads",
                    "poolSize",
                    "corePoolSize",
                    "maxPoolSize",
                    "queueSize",
                    "queueRemainingCapacity",
                    "queueUtilizationPercent");

            // Khóa 1 worker và nhồi đúng 9/10 task vào hàng đợi để đạt chính xác ngưỡng 90% DEGRADED
            pool.execute(() -> {
                blockerStarted.countDown();
                try {
                    releaseBlocker.await(5L, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(blockerStarted.await(3L, TimeUnit.SECONDS)).isTrue();

            for (int i = 0; i < 9; i++) {
                pool.execute(() -> { });
            }

            Health degradedHealth = indicator.health();
            assertThat(degradedHealth.getStatus().getCode())
                    .isEqualTo(OrderAsyncPoolHealthIndicator.STATUS_DEGRADED);
            assertThat(degradedHealth.getDetails().get("queueSize")).isEqualTo(9);
            assertThat(degradedHealth.getDetails().get("queueRemainingCapacity")).isEqualTo(1);
            assertThat(degradedHealth.getDetails().get("queueUtilizationPercent")).isEqualTo(90.0);

            releaseBlocker.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(3L, TimeUnit.SECONDS)).isTrue();

            Health downHealth = indicator.health();
            assertThat(downHealth.getStatus()).isEqualTo(Status.DOWN);
        } finally {
            releaseBlocker.countDown();
            pool.shutdownNow();
            try {
                pool.awaitTermination(3L, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private double readMetricValue(String adminJwt, String metricName) throws Exception {
        MvcResult result = mockMvc.perform(get("/actuator/metrics/{metric}", metricName)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode measurements = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("measurements");
        assertThat(measurements.isArray()).isTrue();
        assertThat(measurements.size()).isGreaterThan(0);
        return measurements.get(0).path("value").asDouble();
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
