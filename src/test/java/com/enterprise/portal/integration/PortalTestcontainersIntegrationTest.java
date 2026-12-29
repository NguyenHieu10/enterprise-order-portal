package com.enterprise.portal.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.endsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.dto.request.CancelOrderRequest;
import com.enterprise.portal.dto.request.CreateProductRequest;
import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.OrderItemRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.dto.request.UpdateOrderStatusRequest;
import com.enterprise.portal.dto.request.UpsertProductSpecRequest;
import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.entity.mongo.ProductSpecDocument;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.entity.mysql.UserStatus;
import com.enterprise.portal.event.MongoOrderAuditWriter;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.security.JwtAuthenticationFilter;
import com.enterprise.portal.security.PortalUserDetails;
import com.enterprise.portal.service.OrderIdempotencyService;
import com.enterprise.portal.util.RedisKeys;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Isolated end-to-end integration tests running against ephemeral Testcontainers 2.0.5
 * (MySQL 8.0 + MongoDB 7.0 + Redis 7.2) combined with comprehensive Spring Security Test RBAC checks.
 */
class PortalTestcontainersIntegrationTest extends AbstractTestcontainersIntegrationTest {

    private static final String TEST_USERNAME_PREFIX = "tc_it_";
    private static final String TEST_SKU_PREFIX = "TC-IT-";
    private static final String TEST_PASSWORD = "PortalTc#2026";
    private static final Duration ASYNC_AUDIT_TIMEOUT = Duration.ofSeconds(5);

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final ProductRepository productRepository;
    private final StringRedisTemplate redisTemplate;
    private final MongoTemplate mongoTemplate;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    PortalTestcontainersIntegrationTest(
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
    @DisplayName("TC-01: Boots isolated MySQL/MongoDB/Redis containers and runs Flyway V1/V2 migrations cleanly")
    void freshTestcontainersEnvironment_shouldRunFlywayMigrationsAndIsolateContainers() {
        assertThat(MYSQL.isRunning()).isTrue();
        assertThat(MONGO.isRunning()).isTrue();
        assertThat(REDIS.isRunning()).isTrue();

        // Chứng minh JdbcTemplate trỏ thẳng vào container tạm chứ không rơi về order_portal_db local
        assertThat(jdbcTemplate.queryForObject("SELECT DATABASE()", String.class))
                .isEqualTo("order_portal_tc_db");

        List<String> appliedVersions = jdbcTemplate.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success = 1 AND version IS NOT NULL ORDER BY installed_rank",
                String.class);
        assertThat(appliedVersions).contains("1", "2");

        List<String> roleCodes = jdbcTemplate.queryForList("SELECT code FROM roles ORDER BY code", String.class);
        assertThat(roleCodes).containsExactlyInAnyOrder(Role.ROLE_ADMIN, Role.ROLE_STAFF, Role.ROLE_CUSTOMER);

        Integer seedProductCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM products", Integer.class);
        assertThat(seedProductCount).isNotNull().isGreaterThanOrEqualTo(3);

        assertThat(mongoTemplate.getDb().getName()).isEqualTo("order_portal_tc_logs");
        String pong = redisTemplate.execute((RedisCallback<String>) RedisConnection::ping);
        assertThat(pong).isEqualTo("PONG");
    }

    @Test
    @DisplayName("TC-02: Executes full polyglot order lifecycle across MySQL, Redis cache/idempotency, and MongoDB audit")
    void endToEndPolyglotOrderLifecycle_shouldSpanMySqlRedisAndMongoInIsolatedContainers() throws Exception {
        String staffUsername = TEST_USERNAME_PREFIX + "staff_02";
        String customerUsername = TEST_USERNAME_PREFIX + "cust_02";
        registerUserWithRole(staffUsername, TEST_PASSWORD, "TC Staff 02", Role.ROLE_STAFF);
        Long customerId = registerUserWithRole(customerUsername, TEST_PASSWORD, "TC Customer 02", null);

        String staffToken = loginViaApi(staffUsername, TEST_PASSWORD);
        String customerToken = loginViaApi(customerUsername, TEST_PASSWORD);

        // 1. STAFF tạo sản phẩm mới trên MySQL (stock = 5) và lưu thông số động trên MongoDB
        CreateProductRequest createReq = new CreateProductRequest(
                TEST_SKU_PREFIX + "POLY-01",
                "Workstation Laptop TC",
                "LAPTOP",
                new BigDecimal("1500.00"),
                5);
        MvcResult createProductResult = mockMvc.perform(post("/api/v1/products")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, bearer(staffToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createReq)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.stock").value(5))
                .andReturn();
        Long productId = objectMapper.readTree(createProductResult.getResponse().getContentAsString())
                .path("data")
                .path("id")
                .asLong();

        UpsertProductSpecRequest specReq = new UpsertProductSpecRequest(
                Map.of("cpu", "Apple M4 Pro", "ramGb", 32, "storage", "1TB NVMe"),
                List.of("flagship", "workstation"));
        mockMvc.perform(put("/api/v1/products/{id}/specs", productId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, bearer(staffToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(specReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.productId").value(productId))
                .andExpect(jsonPath("$.data.attributes.cpu").value("Apple M4 Pro"));
        assertThat(mongoTemplate.exists(
                Query.query(Criteria.where("productId").is(productId)),
                ProductSpecDocument.class)).isTrue();

        // 2. CUSTOMER đọc chi tiết sản phẩm -> nạp cache Redis (Cache-Aside)
        mockMvc.perform(get("/api/v1/products/{id}", productId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, bearer(customerToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(productId))
                .andExpect(jsonPath("$.data.stock").value(5));
        String productCacheKey = RedisKeys.productCacheKey(productId);
        assertThat(redisTemplate.hasKey(productCacheKey)).isTrue();

        // 3. CUSTOMER đặt đơn kèm Idempotency-Key -> trừ kho MySQL & evict cache Redis ở AFTER_COMMIT
        String idempotencyKey = "tc-it-idem-poly-02";
        PlaceOrderRequest orderReq = new PlaceOrderRequest(List.of(new OrderItemRequest(productId, 2)));
        MvcResult placeOrderResult = mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, bearer(customerToken))
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(orderReq)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value(OrderStatus.PENDING.name()))
                .andReturn();
        Long orderId = objectMapper.readTree(placeOrderResult.getResponse().getContentAsString())
                .path("data")
                .path("id")
                .asLong();

        assertThat(productRepository.findById(productId).orElseThrow().getStock()).isEqualTo(3);
        assertThat(redisTemplate.hasKey(productCacheKey)).isFalse();

        // 4. Replay chính xác Idempotency-Key cũ -> trả lại đúng orderId, không trừ kho lần 2
        mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, bearer(customerToken))
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(orderReq)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.id").value(orderId));
        assertThat(productRepository.findById(productId).orElseThrow().getStock()).isEqualTo(3);
        Integer customerOrderCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE customer_id = ?",
                Integer.class,
                customerId);
        assertThat(customerOrderCount).isEqualTo(1);

        // 5. STAFF xác nhận đơn (PENDING -> CONFIRMED -> STATUS_CHANGED) và CUSTOMER hủy đơn (CONFIRMED -> CANCELLED) hoàn tồn kho về 5
        mockMvc.perform(patch("/api/v1/orders/{id}/status", orderId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, bearer(staffToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new UpdateOrderStatusRequest(OrderStatus.CONFIRMED, "Confirmed in TC-02"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(OrderStatus.CONFIRMED.name()));

        mockMvc.perform(post("/api/v1/orders/{id}/cancel", orderId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, bearer(customerToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CancelOrderRequest("Customer cancelled in TC-02"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(OrderStatus.CANCELLED.name()));
        assertThat(productRepository.findById(productId).orElseThrow().getStock()).isEqualTo(5);

        // 6. Chờ async MongoDB audit writer ghi đủ 3 bản ghi CREATED + STATUS_CHANGED + CANCELLED rồi kiểm chứng qua API
        awaitAuditLogCount(orderId, 3);
        MvcResult auditResult = mockMvc.perform(get("/api/v1/orders/{id}/audit-logs", orderId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, bearer(staffToken)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode auditItems = objectMapper.readTree(auditResult.getResponse().getContentAsString()).path("data");
        assertThat(auditItems.isArray()).isTrue();
        List<String> actions = new ArrayList<>();
        for (JsonNode item : auditItems) {
            actions.add(item.path("action").asString());
        }
        assertThat(actions).containsExactlyInAnyOrder(
                MongoOrderAuditWriter.ACTION_CREATED,
                MongoOrderAuditWriter.ACTION_STATUS_CHANGED,
                MongoOrderAuditWriter.ACTION_CANCELLED);
    }

    @Test
    @DisplayName("TC-03: Enforces complete API, Actuator, and Backoffice RBAC matrix using Spring Security Test")
    void springSecurityTest_shouldEnforceFullApiActuatorAndBackofficeRbacMatrix() throws Exception {
        String validProductPayload = objectMapper.writeValueAsString(new CreateProductRequest(
                TEST_SKU_PREFIX + "RBAC-01",
                "RBAC Guard Product",
                "LAPTOP",
                new BigDecimal("999.00"),
                1));

        // 1. Anonymous trên cả 3 SecurityFilterChain
        mockMvc.perform(get("/api/v1/products"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));
        mockMvc.perform(get("/actuator/metrics"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
        mockMvc.perform(get("/admin/dashboard"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", endsWith("/admin/login")));

        // 2. ROLE_CUSTOMER: chỉ đọc danh mục sản phẩm, bị chặn mọi endpoint quản trị/Actuator/Backoffice
        mockMvc.perform(get("/api/v1/products").with(user("tc_sec_cust").roles("CUSTOMER")))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/products")
                        .with(user("tc_sec_cust").roles("CUSTOMER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validProductPayload))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
        mockMvc.perform(delete("/api/v1/products/1").with(user("tc_sec_cust").roles("CUSTOMER")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
        mockMvc.perform(get("/api/v1/orders").with(user("tc_sec_cust").roles("CUSTOMER")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
        mockMvc.perform(patch("/api/v1/orders/1/status")
                        .with(user("tc_sec_cust").roles("CUSTOMER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new UpdateOrderStatusRequest(OrderStatus.CONFIRMED, "Unauthorized status change"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
        mockMvc.perform(get("/actuator/metrics").with(user("tc_sec_cust").roles("CUSTOMER")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
        mockMvc.perform(get("/admin/dashboard").with(user("tc_sec_cust").roles("CUSTOMER")))
                .andExpect(status().isForbidden());

        // 3. ROLE_STAFF: vận hành đơn hàng & Backoffice, bị chặn các hành động chỉ dành cho ADMIN
        mockMvc.perform(get("/api/v1/orders").with(user("tc_sec_staff").roles("STAFF")))
                .andExpect(status().isOk());
        mockMvc.perform(get("/admin/dashboard").with(user("tc_sec_staff").roles("STAFF")))
                .andExpect(status().isOk());
        mockMvc.perform(delete("/api/v1/products/1").with(user("tc_sec_staff").roles("STAFF")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
        mockMvc.perform(post("/api/v1/auth/users/1/lock").with(user("tc_sec_staff").roles("STAFF")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
        mockMvc.perform(get("/actuator/metrics").with(user("tc_sec_staff").roles("STAFF")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        // 4. ROLE_ADMIN: truy cập Actuator metrics/info & Backoffice, nhưng /actuator/env vẫn bị chặn tuyệt đối (denyAll)
        mockMvc.perform(get("/actuator/metrics").with(user("tc_sec_admin").roles("ADMIN")))
                .andExpect(status().isOk());
        mockMvc.perform(get("/actuator/info").with(user("tc_sec_admin").roles("ADMIN")))
                .andExpect(status().isOk());
        mockMvc.perform(get("/admin/dashboard").with(user("tc_sec_admin").roles("ADMIN")))
                .andExpect(status().isOk());
        mockMvc.perform(get("/actuator/env").with(user("tc_sec_admin").roles("ADMIN")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
    }

    @Test
    @DisplayName("TC-04: Binds custom PortalUserDetails via SecurityMockMvcRequestPostProcessors.user() and blocks IDOR")
    void springSecurityTest_customPortalUserDetails_shouldBindPrincipalAndBlockIdor() throws Exception {
        // Default MockMvc user (org.springframework.security.core.userdetails.User) không khớp kiểu PortalUserDetails -> principal == null -> 401
        mockMvc.perform(get("/api/v1/auth/me").with(user("plain_spring_user").roles("CUSTOMER")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

        PortalUserDetails ownerPrincipal = new PortalUserDetails(
                501L,
                "tc_it_owner_501",
                "",
                "Owner Five Zero One",
                UserStatus.ACTIVE,
                List.of(Role.ROLE_CUSTOMER));
        PortalUserDetails otherCustomerPrincipal = new PortalUserDetails(
                502L,
                "tc_it_other_502",
                "",
                "Other Customer Five Zero Two",
                UserStatus.ACTIVE,
                List.of(Role.ROLE_CUSTOMER));

        // 1. Truyền trực tiếp PortalUserDetails để @AuthenticationPrincipal bind đúng kiểu và trả đủ metadata
        mockMvc.perform(get("/api/v1/auth/me").with(user(ownerPrincipal)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(501))
                .andExpect(jsonPath("$.data.username").value("tc_it_owner_501"))
                .andExpect(jsonPath("$.data.fullName").value("Owner Five Zero One"))
                .andExpect(jsonPath("$.data.roles[0]").value(Role.ROLE_CUSTOMER));

        // 2. Seed sản phẩm và tạo đơn thuộc chủ sở hữu userId = 501
        Product seeded = seedProduct(
                TEST_SKU_PREFIX + "IDOR-04",
                "IDOR Test Monitor",
                "MONITOR",
                "400.00",
                4,
                ProductStatus.ACTIVE);
        PlaceOrderRequest orderReq = new PlaceOrderRequest(List.of(new OrderItemRequest(seeded.getId(), 2)));
        MvcResult placeResult = mockMvc.perform(post("/api/v1/orders")
                        .with(user(ownerPrincipal))
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, "tc-it-idem-idor-501")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(orderReq)))
                .andExpect(status().isCreated())
                .andReturn();
        Long orderId = objectMapper.readTree(placeResult.getResponse().getContentAsString())
                .path("data")
                .path("id")
                .asLong();
        assertThat(productRepository.findById(seeded.getId()).orElseThrow().getStock()).isEqualTo(2);

        // 3. Khách hàng khác (userId = 502) cố hủy đơn của 501 -> bị chặn 403 FORBIDDEN (chống IDOR)
        mockMvc.perform(post("/api/v1/orders/{id}/cancel", orderId)
                        .with(user(otherCustomerPrincipal))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CancelOrderRequest("Attempted IDOR cancel"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
        assertThat(productRepository.findById(seeded.getId()).orElseThrow().getStock()).isEqualTo(2);

        // 4. Đúng chủ đơn (userId = 501) hủy đơn thành công -> hoàn lại tồn kho về 4
        mockMvc.perform(post("/api/v1/orders/{id}/cancel", orderId)
                        .with(user(ownerPrincipal))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CancelOrderRequest("Owner self-cancel"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(OrderStatus.CANCELLED.name()));
        assertThat(productRepository.findById(seeded.getId()).orElseThrow().getStock()).isEqualTo(4);

        // Chờ luồng async MongoDB ghi xong trước khi @AfterEach dọn dữ liệu
        awaitAuditLogCount(orderId, 2);
    }

    @Test
    @DisplayName("TC-05: Rolls back failed oversell order cleanly with zero audit logs and released Redis idempotency lock")
    void testcontainersRollback_shouldNotLeakAuditLogsOrLockIdempotencyKeyOnOversell() throws Exception {
        Product seeded = seedProduct(
                TEST_SKU_PREFIX + "ROLLBACK-05",
                "Limited GPU TC",
                "GPU",
                "1200.00",
                2,
                ProductStatus.ACTIVE);
        String customerUsername = TEST_USERNAME_PREFIX + "cust_05";
        Long customerId = registerUserWithRole(customerUsername, TEST_PASSWORD, "TC Customer 05", null);
        String customerToken = loginViaApi(customerUsername, TEST_PASSWORD);

        long auditCountBefore = mongoTemplate.count(new Query(), OrderAuditLog.class);

        String idempotencyKey = "tc-it-idem-rollback-05";
        PlaceOrderRequest oversellReq = new PlaceOrderRequest(List.of(new OrderItemRequest(seeded.getId(), 5)));
        mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, bearer(customerToken))
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(oversellReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.INSUFFICIENT_STOCK.getCode()));

        // Xác nhận MySQL rollback toàn vẹn, 0 audit log rò rỉ sang MongoDB và khóa Idempotency trên Redis đã được nhả
        assertThat(productRepository.findById(seeded.getId()).orElseThrow().getStock()).isEqualTo(2);
        Integer failedOrderCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE customer_id = ?",
                Integer.class,
                customerId);
        assertThat(failedOrderCount).isZero();
        assertThat(mongoTemplate.count(new Query(), OrderAuditLog.class)).isEqualTo(auditCountBefore);

        String redisIdempotencyKey = RedisKeys.orderIdempotencyKey(customerId + ":" + idempotencyKey);
        assertThat(redisTemplate.hasKey(redisIdempotencyKey)).isFalse();

        // Retry cùng Idempotency-Key với số lượng hợp lệ (qty = 1) phải thành công 201 Created
        PlaceOrderRequest validRetryReq = new PlaceOrderRequest(List.of(new OrderItemRequest(seeded.getId(), 1)));
        MvcResult retryResult = mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, bearer(customerToken))
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(validRetryReq)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value(OrderStatus.PENDING.name()))
                .andReturn();
        Long createdOrderId = objectMapper.readTree(retryResult.getResponse().getContentAsString())
                .path("data")
                .path("id")
                .asLong();

        assertThat(productRepository.findById(seeded.getId()).orElseThrow().getStock()).isEqualTo(1);
        awaitAuditLogCount(createdOrderId, 1);
    }

    private Long registerUserWithRole(String username, String password, String fullName, String extraRole)
            throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new RegisterRequest(username, password, fullName))))
                .andExpect(status().isCreated())
                .andReturn();
        Long userId = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data")
                .path("id")
                .asLong();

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
        return userId;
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

    private void awaitAuditLogCount(Long orderId, long expectedMinimumCount) {
        long deadlineNanos = System.nanoTime() + ASYNC_AUDIT_TIMEOUT.toNanos();
        Query query = Query.query(Criteria.where("orderId").is(orderId));
        long count = mongoTemplate.count(query, OrderAuditLog.class);
        // Dùng phép trừ có dấu để an toàn tuyệt đối khi System.nanoTime() wrap-around 64-bit
        while (count < expectedMinimumCount && System.nanoTime() - deadlineNanos < 0L) {
            // LockSupport.parkNanos trả về ngay lập tức nếu luồng bị ngắt, thoát sớm tránh busy-spin
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            LockSupport.parkNanos(Duration.ofMillis(25).toNanos());
            count = mongoTemplate.count(query, OrderAuditLog.class);
        }
        assertThat(count)
                .as("Expected at least %d MongoDB audit logs for orderId=%d", expectedMinimumCount, orderId)
                .isGreaterThanOrEqualTo(expectedMinimumCount);
    }

    private static String bearer(String token) {
        return JwtAuthenticationFilter.BEARER_PREFIX + token;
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

        // Dọn đơn hàng của principal giả lập (userId = 501 / 502) trong TC-04
        List<Long> mockPrincipalOrderIds = jdbcTemplate.queryForList(
                "SELECT id FROM orders WHERE customer_id IN (501, 502)",
                Long.class);
        if (!mockPrincipalOrderIds.isEmpty()) {
            mongoTemplate.remove(Query.query(Criteria.where("orderId").in(mockPrincipalOrderIds)), OrderAuditLog.class);
            jdbcTemplate.update("DELETE FROM orders WHERE customer_id IN (501, 502)");
        }
        for (Long mockUserId : List.of(501L, 502L)) {
            Set<String> mockPrincipalIdempKeys = redisTemplate.keys("portal:order:idempotency:" + mockUserId + ":*");
            if (mockPrincipalIdempKeys != null && !mockPrincipalIdempKeys.isEmpty()) {
                redisTemplate.delete(mockPrincipalIdempKeys);
            }
        }

        List<Long> productIds = jdbcTemplate.queryForList(
                "SELECT id FROM products WHERE sku LIKE ?",
                Long.class,
                TEST_SKU_PREFIX + "%");
        if (!productIds.isEmpty()) {
            mongoTemplate.remove(Query.query(Criteria.where("productId").in(productIds)), ProductSpecDocument.class);
            for (Long productId : productIds) {
                redisTemplate.delete(List.of(
                        RedisKeys.productCacheKey(productId),
                        RedisKeys.productNullCacheKey(productId)));
            }
        }

        jdbcTemplate.update(
                "DELETE ur FROM user_roles ur JOIN users u ON ur.user_id = u.id WHERE u.username LIKE ?",
                TEST_USERNAME_PREFIX + "%");
        jdbcTemplate.update("DELETE FROM users WHERE username LIKE ?", TEST_USERNAME_PREFIX + "%");
        jdbcTemplate.update("DELETE FROM products WHERE sku LIKE ?", TEST_SKU_PREFIX + "%");
    }
}
