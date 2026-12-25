package com.enterprise.portal.controller.view;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.dto.request.AdjustStockRequest;
import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.OrderItemRequest;
import com.enterprise.portal.dto.request.PlaceOrderRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.dto.request.UpdateOrderStatusRequest;
import com.enterprise.portal.entity.mongo.OrderAuditLog;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.service.OrderIdempotencyService;
import com.enterprise.portal.util.RedisKeys;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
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
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Integration tests verifying the Backoffice Session-to-JWT bridge ({@code POST /admin/session-token}),
 * live end-to-end API operations driven by session-issued tokens, and CSP-compliant Backoffice templates/JS.
 */
@SpringBootTest
@AutoConfigureMockMvc
class AdminBackofficeAjaxBridgeTest {

    private static final String TEST_USERNAME_PREFIX = "ajax_it_";
    private static final String TEST_SKU_PREFIX = "AJAX-IT-";
    private static final String TEST_PASSWORD = "PortalAjax#2026";
    private static final long AUDIT_POLL_TIMEOUT_SECONDS = 5L;

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final ProductRepository productRepository;
    private final StringRedisTemplate redisTemplate;
    private final MongoTemplate mongoTemplate;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    AdminBackofficeAjaxBridgeTest(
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
    void sessionTokenBridge_shouldEnforceSessionCsrfRbacAndNoStoreCacheHeaders() throws Exception {
        String staffUser = TEST_USERNAME_PREFIX + "staff_bridge";
        String customerUser = TEST_USERNAME_PREFIX + "customer_bridge";
        registerUserWithRole(staffUser, TEST_PASSWORD, "Bridge Staff", Role.ROLE_STAFF);
        registerUserWithRole(customerUser, TEST_PASSWORD, "Bridge Customer", null);

        // Chưa đăng nhập gọi POST /admin/session-token -> 302 redirect sang /admin/login
        mockMvc.perform(post("/admin/session-token").with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", endsWith("/admin/login")));

        MockHttpSession staffSession = loginViaForm(staffUser, TEST_PASSWORD);
        // Thiếu CSRF token phải bị chặn 403 Forbidden
        mockMvc.perform(post("/admin/session-token").session(staffSession))
                .andExpect(status().isForbidden());

        MockHttpSession customerSession = loginViaForm(customerUser, TEST_PASSWORD);
        // ROLE_CUSTOMER không được phép xin Backoffice session token
        mockMvc.perform(post("/admin/session-token").session(customerSession).with(csrf()))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/admin/session-token").session(staffSession).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andExpect(header().string(HttpHeaders.PRAGMA, containsString("no-cache")))
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.data.expiresInSeconds", greaterThan(0)))
                .andExpect(jsonPath("$.data.username").value(staffUser))
                .andExpect(jsonPath("$.data.roles", hasItem(Role.ROLE_STAFF)));
    }

    @Test
    void sessionTokenBridge_shouldRejectLockedOrDemotedUserEvenWithActiveSession() throws Exception {
        String lockedStaff = TEST_USERNAME_PREFIX + "staff_locked";
        String demotedStaff = TEST_USERNAME_PREFIX + "staff_demoted";
        registerUserWithRole(lockedStaff, TEST_PASSWORD, "Locked Staff", Role.ROLE_STAFF);
        registerUserWithRole(demotedStaff, TEST_PASSWORD, "Demoted Staff", Role.ROLE_STAFF);

        MockHttpSession lockedSession = loginViaForm(lockedStaff, TEST_PASSWORD);
        jdbcTemplate.update("UPDATE users SET status = 'LOCKED' WHERE username = ?", lockedStaff);

        mockMvc.perform(post("/admin/session-token").session(lockedSession).with(csrf()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
        assertThat(lockedSession.isInvalid()).isTrue();

        MockHttpSession demotedSession = loginViaForm(demotedStaff, TEST_PASSWORD);
        jdbcTemplate.update(
                """
                DELETE ur FROM user_roles ur
                  JOIN users u ON ur.user_id = u.id
                  JOIN roles r ON ur.role_id = r.id
                 WHERE u.username = ?
                   AND r.code = ?
                """,
                demotedStaff,
                Role.ROLE_STAFF);

        mockMvc.perform(post("/admin/session-token").session(demotedSession).with(csrf()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        assertThat(demotedSession.isInvalid()).isTrue();
    }

    @Test
    void backofficeEndToEndWorkflow_usingSessionIssuedJwt_shouldDriveProductsOrdersAndMongoAuditLogs()
            throws Exception {
        String staffUser = TEST_USERNAME_PREFIX + "staff_e2e";
        String customerUser = TEST_USERNAME_PREFIX + "customer_e2e";
        registerUserWithRole(staffUser, TEST_PASSWORD, "E2E Staff", Role.ROLE_STAFF);
        registerUserWithRole(customerUser, TEST_PASSWORD, "E2E Customer", null);

        Product seeded = seedProduct(
                TEST_SKU_PREFIX + "LAPTOP-01",
                "Ajax Portal Laptop",
                "LAPTOP",
                "1500.00",
                10,
                ProductStatus.ACTIVE);

        MockHttpSession staffSession = loginViaForm(staffUser, TEST_PASSWORD);
        String staffJwt = issueSessionToken(staffSession);

        mockMvc.perform(get("/api/v1/products")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + staffJwt)
                        .param("keyword", TEST_SKU_PREFIX))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].sku").value(seeded.getSku()));

        mockMvc.perform(patch("/api/v1/products/{id}/stock", seeded.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + staffJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new AdjustStockRequest(5))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stock").value(15));

        String customerJwt = loginViaApi(customerUser, TEST_PASSWORD);
        PlaceOrderRequest orderRequest = new PlaceOrderRequest(List.of(new OrderItemRequest(seeded.getId(), 2)));
        MvcResult createOrderResult = mockMvc.perform(post("/api/v1/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerJwt)
                        .header(OrderIdempotencyService.IDEMPOTENCY_KEY_HEADER, "ajax-it-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(orderRequest)))
                .andExpect(status().isCreated())
                .andReturn();
        Long orderId = objectMapper.readTree(createOrderResult.getResponse().getContentAsString())
                .path("data")
                .path("id")
                .asLong();

        mockMvc.perform(get("/api/v1/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + staffJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].id", hasItem(orderId.intValue())));

        mockMvc.perform(patch("/api/v1/orders/{id}/status", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + staffJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new UpdateOrderStatusRequest(OrderStatus.CONFIRMED, "Confirmed in backoffice"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CONFIRMED"));

        // Dùng hiệu có dấu với System.nanoTime() tránh lỗi wrap-around 64-bit khi đợi async MongoDB audit log
        JsonNode auditItems = awaitAuditLogs(orderId, staffJwt, 2);
        List<String> actions = auditItems.valueStream()
                .map(node -> node.path("action").asString())
                .toList();
        assertThat(actions).contains("CREATED", "STATUS_CHANGED");
    }

    @Test
    void backofficeInteractiveViews_shouldRenderModalsAndScriptsWithoutInlineEventHandlers() throws Exception {
        String adminUser = TEST_USERNAME_PREFIX + "admin_views";
        String staffUser = TEST_USERNAME_PREFIX + "staff_views";
        registerUserWithRole(adminUser, TEST_PASSWORD, "Views Admin", Role.ROLE_ADMIN);
        registerUserWithRole(staffUser, TEST_PASSWORD, "Views Staff", Role.ROLE_STAFF);

        MockHttpSession adminSession = loginViaForm(adminUser, TEST_PASSWORD);
        mockMvc.perform(get("/admin/products").session(adminSession))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"productsTableBody\"")))
                .andExpect(content().string(containsString("id=\"productFormModal\"")))
                .andExpect(content().string(containsString("id=\"adjustStockModal\"")))
                .andExpect(content().string(containsString("id=\"productSpecModal\"")))
                .andExpect(content().string(containsString("/js/admin-products.js")))
                .andExpect(content().string(containsString("data-is-admin=\"true\"")))
                .andExpect(content().string(not(containsString("onclick="))));

        MockHttpSession staffSession = loginViaForm(staffUser, TEST_PASSWORD);
        mockMvc.perform(get("/admin/products").session(staffSession))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-is-admin=\"false\"")))
                .andExpect(content().string(not(containsString("onclick="))));

        mockMvc.perform(get("/admin/orders").session(staffSession))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"ordersTableBody\"")))
                .andExpect(content().string(containsString("id=\"updateStatusModal\"")))
                .andExpect(content().string(containsString("id=\"cancelOrderModal\"")))
                .andExpect(content().string(containsString("id=\"auditLogModal\"")))
                .andExpect(content().string(containsString("/js/admin-orders.js")))
                .andExpect(content().string(not(containsString("onclick="))));
    }

    @Test
    void staticJsAssets_shouldBeAccessibleAndNeverUseLocalStorageForTokens() throws Exception {
        for (String scriptPath : List.of("/js/admin-common.js", "/js/admin-products.js", "/js/admin-orders.js")) {
            mockMvc.perform(get(scriptPath))
                    .andExpect(status().isOk())
                    .andExpect(content().string(not(containsString("localStorage"))))
                    .andExpect(content().string(not(containsString("sessionStorage"))))
                    .andExpect(content().string(not(containsString(".html("))));
        }

        mockMvc.perform(get("/js/admin-products.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("sortDir")));
    }

    private MockHttpSession loginViaForm(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/admin/login")
                        .with(csrf())
                        .param("username", username)
                        .param("password", password))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/dashboard"))
                .andReturn();
        MockHttpSession session = (MockHttpSession) result.getRequest().getSession(false);
        assertThat(session).isNotNull();
        return session;
    }

    private String issueSessionToken(MockHttpSession session) throws Exception {
        MvcResult result = mockMvc.perform(post("/admin/session-token").session(session).with(csrf()))
                .andExpect(status().isOk())
                .andReturn();
        String token = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data")
                .path("accessToken")
                .asString();
        assertThat(token).isNotBlank();
        return token;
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

    private JsonNode awaitAuditLogs(Long orderId, String bearerToken, int expectedMinCount) throws Exception {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(AUDIT_POLL_TIMEOUT_SECONDS);
        JsonNode latest = null;
        while (System.nanoTime() - deadlineNanos < 0L) {
            MvcResult result = mockMvc.perform(get("/api/v1/orders/{id}/audit-logs", orderId)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerToken))
                    .andExpect(status().isOk())
                    .andReturn();
            latest = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
            if (latest.isArray() && latest.size() >= expectedMinCount) {
                return latest;
            }
            Thread.sleep(50L);
        }
        assertThat(latest).isNotNull();
        assertThat(latest.size()).isGreaterThanOrEqualTo(expectedMinCount);
        return latest;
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
