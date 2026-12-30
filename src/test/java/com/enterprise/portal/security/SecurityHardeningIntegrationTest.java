package com.enterprise.portal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.OrderItemRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.entity.mysql.UserStatus;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.service.OrderIdempotencyService;
import com.enterprise.portal.util.RedisKeys;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Integration tests verifying RBAC enforcement on {@code DISCONTINUED} product transitions,
 * brute-force rate limiting, X-Forwarded-For anti-spoofing, customer self-service order queries with anti-IDOR,
 * and immediate Backoffice SSR session revocation when an account is locked.
 */
@SpringBootTest
@AutoConfigureMockMvc
class SecurityHardeningIntegrationTest {

    private static final String TEST_SKU_PREFIX = "SEC-HARD-";
    private static final String TEST_USERNAME_PREFIX = "sec_hard_";

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final ProductRepository productRepository;
    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final MongoTemplate mongoTemplate;

    @Autowired
    SecurityHardeningIntegrationTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            ProductRepository productRepository,
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate,
            MongoTemplate mongoTemplate) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.productRepository = productRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.mongoTemplate = mongoTemplate;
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
    @DisplayName("PUT /api/v1/products/{id} blocks STAFF from transitioning into or out of DISCONTINUED and allows ADMIN")
    void updateProduct_shouldBlockStaffFromDiscontinuedTransitionsAndAllowAdmin() throws Exception {
        Product activeProduct = productRepository.saveAndFlush(Product.builder()
                .sku(TEST_SKU_PREFIX + UUID.randomUUID().toString().substring(0, 8))
                .name("Hardening Laptop")
                .category("LAPTOP")
                .price(new BigDecimal("25000000.00"))
                .stock(5)
                .status(ProductStatus.ACTIVE)
                .build());

        PortalUserDetails staffPrincipal = new PortalUserDetails(
                9001L, "hardening_staff", "", "Hardening Staff", UserStatus.ACTIVE, List.of(Role.ROLE_STAFF));
        PortalUserDetails adminPrincipal = new PortalUserDetails(
                9002L, "hardening_admin", "", "Hardening Admin", UserStatus.ACTIVE, List.of(Role.ROLE_ADMIN));

        String toDiscontinuedBody = """
                {"name":"Hardening Laptop","category":"LAPTOP","price":"25000000.00","status":"DISCONTINUED"}
                """;
        String toActiveBody = """
                {"name":"Hardening Laptop","category":"LAPTOP","price":"25000000.00","status":"ACTIVE"}
                """;

        mockMvc.perform(put("/api/v1/products/" + activeProduct.getId())
                        .with(user(staffPrincipal))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(toDiscontinuedBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        mockMvc.perform(put("/api/v1/products/" + activeProduct.getId())
                        .with(user(adminPrincipal))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(toDiscontinuedBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DISCONTINUED"));

        mockMvc.perform(put("/api/v1/products/" + activeProduct.getId())
                        .with(user(staffPrincipal))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(toActiveBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        mockMvc.perform(put("/api/v1/products/" + activeProduct.getId())
                        .with(user(adminPrincipal))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(toActiveBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ACTIVE"));
    }

    @Test
    @DisplayName("POST /api/v1/auth/login enforces per-IP rate limit and ignores spoofed X-Forwarded-For headers")
    void apiLogin_shouldRateLimitBruteForceEvenWithSpoofedForwardedHeader() throws Exception {
        String payload = "{\"username\":\"nonexistent_brute_user\",\"password\":\"WrongPass@123\"}";

        for (int i = 1; i <= 10; i++) {
            mockMvc.perform(post("/api/v1/auth/login")
                            .header("X-Forwarded-For", "198.51.100." + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isUnauthorized());
        }

        mockMvc.perform(post("/api/v1/auth/login")
                        .header("X-Forwarded-For", "198.51.100.99")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(ErrorCode.RATE_LIMIT_EXCEEDED.getCode()));
    }

    @Test
    @DisplayName("POST /api/v1/auth/register enforces per-IP rate limit")
    void apiRegister_shouldRateLimitAbuse() throws Exception {
        String validDupPayload = "{\"username\":\"sec_hard_reg_brute\",\"password\":\"StrongPass@123\",\"fullName\":\"Brute User\"}";
        for (int i = 1; i <= 10; i++) {
            int expectedStatus = (i == 1) ? 201 : 409;
            mockMvc.perform(post("/api/v1/auth/register")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(validDupPayload))
                    .andExpect(status().is(expectedStatus));
        }

        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validDupPayload))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(ErrorCode.RATE_LIMIT_EXCEEDED.getCode()));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM users WHERE username = ?", Integer.class, "sec_hard_reg_brute"))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("POST /admin/login enforces per-IP rate limit via AdminLoginRateLimitFilter")
    void adminFormLogin_shouldRateLimitBruteForceAttempts() throws Exception {
        for (int i = 1; i <= 10; i++) {
            mockMvc.perform(post("/admin/login")
                            .with(csrf())
                            .header("X-Forwarded-For", "203.0.113." + i)
                            .param("username", "unknown_admin_brute")
                            .param("password", "WrongPass@123"))
                    .andExpect(status().is3xxRedirection());
        }

        mockMvc.perform(post("/admin/login")
                        .with(csrf())
                        .header("X-Forwarded-For", "203.0.113.99")
                        .param("username", "unknown_admin_brute")
                        .param("password", "WrongPass@123"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "60"));
    }

    @Test
    @DisplayName("GET /api/v1/orders/me and GET /api/v1/orders/{id} serve customer's own orders and block IDOR")
    void customerOrders_shouldListOwnOrdersAndEnforceAntiIdorOnDetail() throws Exception {
        Product product = productRepository.saveAndFlush(Product.builder()
                .sku(TEST_SKU_PREFIX + UUID.randomUUID().toString().substring(0, 8))
                .name("Customer Order Mouse")
                .category("ACCESSORY")
                .price(new BigDecimal("1200000.00"))
                .stock(10)
                .status(ProductStatus.ACTIVE)
                .build());

        TestSession custA = registerAndLogin("sec_hard_cust_a", "PassA@123", "Customer Alpha", null);
        TestSession custB = registerAndLogin("sec_hard_cust_b", "PassB@123", "Customer Beta", null);
        TestSession staff = registerAndLogin("sec_hard_staff_v", "PassS@123", "Staff Viewer", Role.ROLE_STAFF);

        String orderPayload = objectMapper.writeValueAsString(
                new PlaceOrderRequest(List.of(new OrderItemRequest(product.getId(), 1))));

        // Customer A đặt đơn A -> xác nhận customerName lưu đúng fullName thật từ JWT claim `fn`
        MvcResult orderARes = mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + custA.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, "sec-hard-ord-a-" + UUID.randomUUID().toString().substring(0, 8))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.customerName").value("Customer Alpha"))
                .andReturn();
        long orderAId = objectMapper.readTree(orderARes.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        // Customer B đặt đơn B
        MvcResult orderBRes = mockMvc.perform(post("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + custB.accessToken())
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, "sec-hard-ord-b-" + UUID.randomUUID().toString().substring(0, 8))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload))
                .andExpect(status().isCreated())
                .andReturn();
        long orderBId = objectMapper.readTree(orderBRes.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        // 1. Customer A gọi GET /api/v1/orders/me kể cả cố tình truyền ?customerId=<custB> -> chỉ trả đúng đơn của A
        mockMvc.perform(get("/api/v1/orders/me")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + custA.accessToken())
                        .param("customerId", String.valueOf(custB.userId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(orderAId))
                .andExpect(jsonPath("$.data.items[0].customerId").value(custA.userId()));

        // 2. Customer A xem chi tiết đơn của mình -> 200 OK
        mockMvc.perform(get("/api/v1/orders/" + orderAId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + custA.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(orderAId));

        // 3. Customer A cố xem chi tiết đơn của Customer B -> 403 FORBIDDEN (chống IDOR)
        mockMvc.perform(get("/api/v1/orders/" + orderBId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + custA.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        // 4. STAFF xem chi tiết đơn của Customer B -> 200 OK
        mockMvc.perform(get("/api/v1/orders/" + orderBId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staff.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(orderBId));
    }

    @Test
    @DisplayName("Locked staff/admin SSR HttpSession is invalidated immediately on next /admin/** page request")
    void lockedBackofficeAccount_shouldInvalidateExistingSsrSessionImmediately() throws Exception {
        TestSession admin = registerAndLogin("sec_hard_adm_lk", "AdminPass@123", "Root Admin", Role.ROLE_ADMIN);
        TestSession staff = registerAndLogin("sec_hard_stf_lk", "StaffPass@123", "Locked Staff", Role.ROLE_STAFF);

        // 1. Staff đăng nhập Backoffice SSR nhận HttpSession hợp lệ và mở /admin/dashboard -> 200 OK
        MvcResult formLogin = mockMvc.perform(post("/admin/login")
                        .with(csrf())
                        .param("username", "sec_hard_stf_lk")
                        .param("password", "StaffPass@123"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/dashboard"))
                .andReturn();
        MockHttpSession staffSession = (MockHttpSession) formLogin.getRequest().getSession(false);
        assertThat(staffSession).isNotNull();

        mockMvc.perform(get("/admin/dashboard").session(staffSession))
                .andExpect(status().isOk());

        // 2. Admin khóa tài khoản Staff -> ghi portal:auth:revoked-before:{staffId} lên Redis
        mockMvc.perform(post("/api/v1/auth/users/" + staff.userId() + "/lock")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + admin.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("LOCKED"));

        // 3. Staff F5 mở lại trang SSR /admin/dashboard bằng session cũ -> bị đá ngay về /admin/login & session bị hủy
        mockMvc.perform(get("/admin/dashboard").session(staffSession))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/login"));
        assertThat(staffSession.isInvalid()).isTrue();
    }

    private TestSession registerAndLogin(String username, String password, String fullName, String extraRole)
            throws Exception {
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new RegisterRequest(username, password, fullName))))
                .andExpect(status().isCreated());

        Long userId = jdbcTemplate.queryForObject(
                "SELECT id FROM users WHERE username = ?", Long.class, username);
        assertThat(userId).isNotNull();

        if (extraRole != null) {
            jdbcTemplate.update(
                    "INSERT IGNORE INTO user_roles (user_id, role_id) SELECT ?, id FROM roles WHERE code = ?",
                    userId, extraRole);
        }

        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(username, password))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(loginResult.getResponse().getContentAsString()).path("data");
        return new TestSession(userId, data.path("accessToken").asString());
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
            redisTemplate.delete(RedisKeys.authUserRevokedBeforeKey(userId));
            Set<String> refreshKeys = redisTemplate.keys("portal:auth:refresh:" + userId + ":*");
            if (refreshKeys != null && !refreshKeys.isEmpty()) {
                redisTemplate.delete(refreshKeys);
            }
            Set<String> idemKeys = redisTemplate.keys("portal:order:idempotency:" + userId + ":*");
            if (idemKeys != null && !idemKeys.isEmpty()) {
                redisTemplate.delete(idemKeys);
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
        jdbcTemplate.update("DELETE FROM products WHERE sku LIKE ?", TEST_SKU_PREFIX + "%");
        jdbcTemplate.update(
                "DELETE FROM user_roles WHERE user_id IN (SELECT id FROM users WHERE username LIKE ?)",
                TEST_USERNAME_PREFIX + "%");
        jdbcTemplate.update("DELETE FROM users WHERE username LIKE ?", TEST_USERNAME_PREFIX + "%");
    }

    private record TestSession(long userId, String accessToken) {
    }
}
