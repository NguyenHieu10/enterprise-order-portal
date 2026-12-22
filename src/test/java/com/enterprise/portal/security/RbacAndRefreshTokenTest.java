package com.enterprise.portal.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.dto.request.AdjustStockRequest;
import com.enterprise.portal.dto.request.CreateProductRequest;
import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.RefreshTokenRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.util.RedisKeys;
import com.enterprise.portal.util.TraceIdFilter;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Integration tests verifying {@code @PreAuthorize} RBAC enforcement, 403 JSON translation in
 * {@code GlobalExceptionHandler}, refresh token rotation on Redis, and token-type confusion prevention.
 */
@SpringBootTest
@AutoConfigureMockMvc
class RbacAndRefreshTokenTest {

    private static final String TEST_USERNAME_PREFIX = "rbac_it_";
    private static final String TEST_SKU_PREFIX = "RBAC-IT-";

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final JwtTokenProvider jwtTokenProvider;
    private final RefreshTokenStore refreshTokenStore;
    private final StringRedisTemplate redisTemplate;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    RbacAndRefreshTokenTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            JwtTokenProvider jwtTokenProvider,
            RefreshTokenStore refreshTokenStore,
            StringRedisTemplate redisTemplate,
            JdbcTemplate jdbcTemplate) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.jwtTokenProvider = jwtTokenProvider;
        this.refreshTokenStore = refreshTokenStore;
        this.redisTemplate = redisTemplate;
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
    void customerRole_shouldBeForbidden403OnStaffAndAdminEndpoints() throws Exception {
        // 1. Đăng ký và đăng nhập tài khoản mặc định ROLE_CUSTOMER
        registerViaApi("rbac_it_customer", "CustPass123!", "Customer User");
        TokenPair tokens = loginViaApi("rbac_it_customer", "CustPass123!");

        // 2. CUSTOMER vẫn được phép xem danh sách sản phẩm
        mockMvc.perform(get("/api/v1/products")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        // 3. Gọi endpoint ghi sản phẩm, xóa sản phẩm và quản trị đơn hàng -> phải trả 403 FORBIDDEN (không bị nuốt thành 500)
        CreateProductRequest createRequest = new CreateProductRequest(
                "RBAC-IT-DENY", "Unauthorized Product", "ACCESSORIES", new BigDecimal("50.00"), 10);
        mockMvc.perform(post("/api/v1/products")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.accessToken())
                        .header(TraceIdFilter.TRACE_ID_HEADER, "trace-rbac-403")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createRequest)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()))
                .andExpect(jsonPath("$.traceId").value("trace-rbac-403"));

        mockMvc.perform(patch("/api/v1/products/1/stock")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new AdjustStockRequest(-1))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        mockMvc.perform(delete("/api/v1/products/1")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        mockMvc.perform(get("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
    }

    @Test
    void staffAndAdminRoles_shouldEnforceDistinctWriteAndDiscontinuePermissions() throws Exception {
        // 1. User ROLE_STAFF được tạo sản phẩm và tra cứu đơn hàng, nhưng bị chặn 403 khi DELETE (discontinue)
        registerViaApi("rbac_it_staff", "StaffPass123!", "Staff User");
        assignRole("rbac_it_staff", Role.ROLE_STAFF);
        TokenPair staffTokens = loginViaApi("rbac_it_staff", "StaffPass123!");

        CreateProductRequest createRequest = new CreateProductRequest(
                "RBAC-IT-001", "Staff Created Product", "LAPTOPS", new BigDecimal("1200.00"), 5);
        MvcResult createResult = mockMvc.perform(post("/api/v1/products")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staffTokens.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createRequest)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.sku").value("RBAC-IT-001"))
                .andReturn();
        long productId = objectMapper.readTree(createResult.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        mockMvc.perform(get("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staffTokens.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        mockMvc.perform(delete("/api/v1/products/" + productId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + staffTokens.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        // 2. User ROLE_ADMIN được phép discontinue sản phẩm (HTTP 200, status=DISCONTINUED)
        registerViaApi("rbac_it_admin", "AdminPass123!", "Admin User");
        assignRole("rbac_it_admin", Role.ROLE_ADMIN);
        TokenPair adminTokens = loginViaApi("rbac_it_admin", "AdminPass123!");

        mockMvc.perform(delete("/api/v1/products/" + productId)
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + adminTokens.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.status").value("DISCONTINUED"));
    }

    @Test
    void login_shouldIssueAccessAndRefreshTokensAndPersistRefreshKeyInRedis() throws Exception {
        registerViaApi("rbac_it_login", "LoginPass123!", "Login User");
        LoginRequest loginRequest = new LoginRequest("rbac_it_login", "LoginPass123!");

        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.data.refreshToken").isNotEmpty())
                .andExpect(jsonPath("$.data.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.data.expiresInSeconds").value(jwtTokenProvider.getAccessTokenExpirationSeconds()))
                .andExpect(jsonPath("$.data.refreshExpiresInSeconds")
                        .value(jwtTokenProvider.getRefreshTokenExpirationSeconds()))
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        String refreshToken = data.path("refreshToken").asString();
        JwtClaimsPayload refreshClaims = jwtTokenProvider.parseRefreshToken(refreshToken);

        // Xác minh key refresh token đã được lưu vào Redis kèm TTL dương
        String redisKey = RedisKeys.authRefreshTokenKey(refreshClaims.userId(), refreshClaims.tokenId());
        assertEquals(Boolean.TRUE, redisTemplate.hasKey(redisKey));
        Long ttlSeconds = redisTemplate.getExpire(redisKey);
        assertNotNull(ttlSeconds);
        assertTrue(ttlSeconds > 0L);

        // Kiểm chứng Fail-Fast khi TTL <= 0 trên RedisRefreshTokenStore
        assertThrows(IllegalArgumentException.class, () -> refreshTokenStore.store(1L, "tok-zero", Duration.ZERO));
        assertThrows(
                IllegalArgumentException.class,
                () -> refreshTokenStore.store(1L, "tok-neg", Duration.ofSeconds(-5)));
    }

    @Test
    void tokenConfusion_shouldRejectRefreshTokenAsBearerAndAccessTokenOnRefreshEndpoint() throws Exception {
        registerViaApi("rbac_it_confuse", "ConfusePass123!", "Confuse User");
        TokenPair tokens = loginViaApi("rbac_it_confuse", "ConfusePass123!");

        // 1. Dùng Refresh Token (typ=REFRESH) làm Bearer header gọi API bảo vệ -> bị từ chối 401 UNAUTHORIZED
        mockMvc.perform(get("/api/v1/auth/me")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.refreshToken()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

        // 2. Dùng Access Token (typ=ACCESS) gửi vào POST /api/v1/auth/refresh -> bị từ chối 401 INVALID_TOKEN
        RefreshTokenRequest wrongTypeRequest = new RefreshTokenRequest(tokens.accessToken());
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(wrongTypeRequest)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_TOKEN.getCode()));
    }

    @Test
    void refresh_shouldRotateTokensAtomicallyAndRejectReplayedOldRefreshToken() throws Exception {
        registerViaApi("rbac_it_rotate", "RotatePass123!", "Rotate User");
        TokenPair initial = loginViaApi("rbac_it_rotate", "RotatePass123!");
        JwtClaimsPayload oldClaims = jwtTokenProvider.parseRefreshToken(initial.refreshToken());
        String oldRedisKey = RedisKeys.authRefreshTokenKey(oldClaims.userId(), oldClaims.tokenId());

        // 1. Gọi /refresh bằng refreshToken1 -> nhận cặp token mới có jti mới
        RefreshTokenRequest refreshRequest = new RefreshTokenRequest(initial.refreshToken());
        MvcResult refreshResult = mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(refreshRequest)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.data.refreshToken").isNotEmpty())
                .andReturn();

        JsonNode data = objectMapper.readTree(refreshResult.getResponse().getContentAsString()).path("data");
        String newAccessToken = data.path("accessToken").asString();
        String newRefreshToken = data.path("refreshToken").asString();
        JwtClaimsPayload newClaims = jwtTokenProvider.parseRefreshToken(newRefreshToken);
        String newRedisKey = RedisKeys.authRefreshTokenKey(newClaims.userId(), newClaims.tokenId());

        assertNotEquals(oldClaims.tokenId(), newClaims.tokenId());
        // Key cũ đã bị xóa nguyên tử trên Redis, key mới đã tồn tại với TTL > 0
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(oldRedisKey)));
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(newRedisKey)));
        Long newTtl = redisTemplate.getExpire(newRedisKey);
        assertNotNull(newTtl);
        assertTrue(newTtl > 0L);

        // 2. Replay attack: dùng lại refreshToken1 đã tiêu hủy -> bị chặn 401 INVALID_TOKEN
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(refreshRequest)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_TOKEN.getCode()));

        // 3. Access Token mới hoạt động bình thường trên endpoint bảo vệ
        mockMvc.perform(get("/api/v1/auth/me")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + newAccessToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("rbac_it_rotate"));
    }

    @Test
    void refresh_shouldReloadLiveStatusAndRolesFromDatabase() throws Exception {
        // 1. Đăng ký CUSTOMER và login lấy refreshToken1
        registerViaApi("rbac_it_live", "LivePass123!", "Live User");
        TokenPair initial = loginViaApi("rbac_it_live", "LivePass123!");

        // 2. Nâng quyền lên ROLE_STAFF trực tiếp dưới MySQL -> gọi /refresh phải nhận ngay quyền mới trong Access Token
        assignRole("rbac_it_live", Role.ROLE_STAFF);
        MvcResult refreshedResult = mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new RefreshTokenRequest(initial.refreshToken()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andReturn();

        JsonNode data = objectMapper.readTree(refreshedResult.getResponse().getContentAsString()).path("data");
        String upgradedAccessToken = data.path("accessToken").asString();
        String nextRefreshToken = data.path("refreshToken").asString();
        JwtClaimsPayload accessClaims = jwtTokenProvider.parseAndValidate(upgradedAccessToken);
        assertTrue(accessClaims.roles().contains(Role.ROLE_STAFF));

        mockMvc.perform(get("/api/v1/orders")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + upgradedAccessToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        // 3. Khóa tài khoản dưới MySQL -> gọi /refresh bằng refreshToken2 phải bị chặn 403 ACCOUNT_DISABLED
        jdbcTemplate.update("UPDATE users SET status = 'LOCKED' WHERE username = ?", "rbac_it_live");
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new RefreshTokenRequest(nextRefreshToken))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.ACCOUNT_DISABLED.getCode()));
    }

    private void registerViaApi(String username, String password, String fullName) throws Exception {
        RegisterRequest request = new RegisterRequest(username, password, fullName);
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated());
    }

    private TokenPair loginViaApi(String username, String password) throws Exception {
        LoginRequest request = new LoginRequest(username, password);
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        return new TokenPair(data.path("accessToken").asString(), data.path("refreshToken").asString());
    }

    private void assignRole(String username, String roleCode) {
        jdbcTemplate.update(
                """
                INSERT IGNORE INTO user_roles (user_id, role_id)
                SELECT u.id, r.id
                  FROM users u
                  JOIN roles r ON r.code = ?
                 WHERE u.username = ?
                """,
                roleCode,
                username);
    }

    private void cleanupTestData() {
        List<Long> userIds = jdbcTemplate.queryForList(
                "SELECT id FROM users WHERE username LIKE ?",
                Long.class,
                TEST_USERNAME_PREFIX + "%");
        for (Long userId : userIds) {
            Set<String> keys = redisTemplate.keys("portal:auth:refresh:" + userId + ":*");
            if (keys != null && !keys.isEmpty()) {
                redisTemplate.delete(keys);
            }
        }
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

    private record TokenPair(String accessToken, String refreshToken) {
    }
}
