package com.enterprise.portal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.entity.mysql.UserStatus;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.util.RedisKeys;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Integration tests verifying RBAC enforcement on {@code DISCONTINUED} product transitions,
 * brute-force rate limiting on REST/Backoffice authentication endpoints, and X-Forwarded-For anti-spoofing.
 */
@SpringBootTest
@AutoConfigureMockMvc
class SecurityHardeningIntegrationTest {

    private static final String TEST_SKU_PREFIX = "SEC-HARD-";
    private static final String TEST_USERNAME_PREFIX = "sec_hard_";

    private final MockMvc mockMvc;
    private final ProductRepository productRepository;
    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;

    @Autowired
    SecurityHardeningIntegrationTest(
            MockMvc mockMvc,
            ProductRepository productRepository,
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate) {
        this.mockMvc = mockMvc;
        this.productRepository = productRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
    }

    @BeforeEach
    void setUp() {
        cleanupTestProducts();
    }

    @AfterEach
    void tearDown() {
        cleanupTestProducts();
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

        // 1. STAFF không được chuyển ACTIVE -> DISCONTINUED qua PUT
        mockMvc.perform(put("/api/v1/products/" + activeProduct.getId())
                        .with(user(staffPrincipal))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(toDiscontinuedBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        // 2. ADMIN được phép chuyển ACTIVE -> DISCONTINUED
        mockMvc.perform(put("/api/v1/products/" + activeProduct.getId())
                        .with(user(adminPrincipal))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(toDiscontinuedBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DISCONTINUED"));

        // 3. STAFF không được mở lại DISCONTINUED -> ACTIVE qua PUT
        mockMvc.perform(put("/api/v1/products/" + activeProduct.getId())
                        .with(user(staffPrincipal))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(toActiveBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        // 4. ADMIN được phép mở lại DISCONTINUED -> ACTIVE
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

        // Request thứ 11 dù tiếp tục đổi X-Forwarded-For vẫn bị chặn 429 theo remoteAddr thật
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

        // Request thứ 11 bị chặn 429 RATE_LIMIT_EXCEEDED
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

    private void cleanupTestProducts() {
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
        jdbcTemplate.update(
                "DELETE FROM user_roles WHERE user_id IN (SELECT id FROM users WHERE username LIKE ?)",
                TEST_USERNAME_PREFIX + "%");
        jdbcTemplate.update("DELETE FROM users WHERE username LIKE ?", TEST_USERNAME_PREFIX + "%");
    }
}
