package com.enterprise.portal.security;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.LogoutRequest;
import com.enterprise.portal.dto.request.RefreshTokenRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.entity.mysql.UserStatus;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.util.RedisKeys;
import jakarta.servlet.FilterChain;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Integration and unit tests verifying Redis JWT blacklist remaining-TTL revocation on logout,
 * anti-cross-user revocation, admin account locking, and Fail-Closed filter behavior during Redis outages.
 */
@SpringBootTest
@AutoConfigureMockMvc
class LogoutAndRevocationTest {

    private static final String TEST_USERNAME_PREFIX = "rev_it_";

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final JwtTokenProvider jwtTokenProvider;
    private final TokenBlacklistService tokenBlacklistService;
    private final StringRedisTemplate redisTemplate;
    private final JdbcTemplate jdbcTemplate;
    private final Set<String> createdBlacklistJtis = new HashSet<>();

    @Autowired
    LogoutAndRevocationTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            JwtTokenProvider jwtTokenProvider,
            TokenBlacklistService tokenBlacklistService,
            StringRedisTemplate redisTemplate,
            JdbcTemplate jdbcTemplate) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.jwtTokenProvider = jwtTokenProvider;
        this.tokenBlacklistService = tokenBlacklistService;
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
    void logout_shouldBlacklistAccessTokenWithRemainingTtlAndRevokeRefreshToken() throws Exception {
        // 1. Đăng ký + đăng nhập user lấy cặp Access + Refresh Token
        registerViaApi("rev_it_logout", "LogoutPass123!", "Logout User");
        TokenPair tokens = loginViaApi("rev_it_logout", "LogoutPass123!");
        JwtClaimsPayload accessClaims = jwtTokenProvider.parseAndValidate(tokens.accessToken());
        JwtClaimsPayload refreshClaims = jwtTokenProvider.parseRefreshToken(tokens.refreshToken());
        createdBlacklistJtis.add(accessClaims.tokenId());

        // 2. Gọi POST /api/v1/auth/logout mang cả Access Token header và Refresh Token body
        mockMvc.perform(post("/api/v1/auth/logout")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LogoutRequest(tokens.refreshToken()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        // 3. Xác minh Access Token jti đã vào Redis Blacklist đúng remaining TTL và Refresh Token đã bị xóa
        String blacklistKey = RedisKeys.authBlacklistKey(accessClaims.tokenId());
        String refreshKey = RedisKeys.authRefreshTokenKey(refreshClaims.userId(), refreshClaims.tokenId());
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(blacklistKey)));
        Long blacklistTtl = redisTemplate.getExpire(blacklistKey);
        assertNotNull(blacklistTtl);
        assertTrue(blacklistTtl > 0L && blacklistTtl <= jwtTokenProvider.getAccessTokenExpirationSeconds());
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(refreshKey)));

        // 4. Access Token vừa logout bị chặn tức thì 401 UNAUTHORIZED
        mockMvc.perform(get("/api/v1/auth/me")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.accessToken()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

        // 5. Refresh Token vừa logout không thể dùng để xoay vòng token mới
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new RefreshTokenRequest(tokens.refreshToken()))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_TOKEN.getCode()));
    }

    @Test
    void logout_withoutBody_shouldStillBlacklistAccessToken() throws Exception {
        registerViaApi("rev_it_nobody", "NoBodyPass123!", "No Body User");
        TokenPair tokens = loginViaApi("rev_it_nobody", "NoBodyPass123!");
        JwtClaimsPayload accessClaims = jwtTokenProvider.parseAndValidate(tokens.accessToken());
        createdBlacklistJtis.add(accessClaims.tokenId());

        // Gửi POST /logout không kèm JSON body vẫn thu hồi Access Token bình thường
        mockMvc.perform(post("/api/v1/auth/logout")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        mockMvc.perform(get("/api/v1/auth/me")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.accessToken()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));
    }

    @Test
    void logout_shouldRejectCrossUserRefreshTokenRevocation() throws Exception {
        registerViaApi("rev_it_user_a", "UserAPass123!", "User A");
        registerViaApi("rev_it_user_b", "UserBPass123!", "User B");
        TokenPair userATokens = loginViaApi("rev_it_user_a", "UserAPass123!");
        TokenPair userBTokens = loginViaApi("rev_it_user_b", "UserBPass123!");

        // User A cố tình truyền Refresh Token của User B khi logout -> bị chặn 401 INVALID_TOKEN
        mockMvc.perform(post("/api/v1/auth/logout")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + userATokens.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LogoutRequest(userBTokens.refreshToken()))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_TOKEN.getCode()));

        // Refresh Token của User B vẫn nguyên vẹn và gọi /refresh thành công bình thường
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new RefreshTokenRequest(userBTokens.refreshToken()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty());
    }

    @Test
    void adminLockUser_shouldImmediatelyRevokeAllExistingAccessTokensAndEnforceAdminRole() throws Exception {
        // 1. Tạo victim (ROLE_CUSTOMER) và admin (ROLE_ADMIN)
        long victimId = registerViaApi("rev_it_victim", "VictimPass123!", "Victim User");
        long adminId = registerViaApi("rev_it_admin", "AdminPass123!", "Admin User");
        assignRole("rev_it_admin", Role.ROLE_ADMIN);

        TokenPair victimTokens = loginViaApi("rev_it_victim", "VictimPass123!");
        TokenPair adminTokens = loginViaApi("rev_it_admin", "AdminPass123!");

        // Trước khi khóa, Access Token của victim truy cập /me bình thường
        mockMvc.perform(get("/api/v1/auth/me")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + victimTokens.accessToken()))
                .andExpect(status().isOk());

        // 2. User thường không được gọi API khóa tài khoản -> 403 FORBIDDEN
        mockMvc.perform(post("/api/v1/auth/users/" + victimId + "/lock")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + victimTokens.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        // 3. Admin tự khóa chính mình -> 400 VALIDATION_ERROR
        mockMvc.perform(post("/api/v1/auth/users/" + adminId + "/lock")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + adminTokens.accessToken()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.VALIDATION_ERROR.getCode()));

        // 4. Admin khóa tài khoản victim -> 200 OK, status=LOCKED, ghi mốc revoked-before lên Redis
        mockMvc.perform(post("/api/v1/auth/users/" + victimId + "/lock")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + adminTokens.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.status").value("LOCKED"));

        String revokedBeforeKey = RedisKeys.authUserRevokedBeforeKey(victimId);
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(revokedBeforeKey)));
        Long revokedBeforeTtl = redisTemplate.getExpire(revokedBeforeKey);
        assertNotNull(revokedBeforeTtl);
        assertTrue(revokedBeforeTtl > 0L);

        // 5. Ngay lập tức (trong cùng 1 giây, không Thread.sleep): Access Token cũ bị chặn 401, Refresh Token bị chặn 403
        mockMvc.perform(get("/api/v1/auth/me")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + victimTokens.accessToken()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new RefreshTokenRequest(victimTokens.refreshToken()))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.ACCOUNT_DISABLED.getCode()));
    }

    @Test
    void blacklistService_shouldSkipAlreadyExpiredTokenAndValidateNegativeTtl() {
        // Token đã hết hạn không ghi rác vào Redis và không ném lỗi "ERR invalid expire time in set"
        tokenBlacklistService.blacklistToken("expired-jti-test", Instant.now().minusSeconds(10));
        assertFalse(tokenBlacklistService.isTokenBlacklisted("expired-jti-test"));

        assertThrows(
                IllegalArgumentException.class,
                () -> tokenBlacklistService.revokeAllUserTokensBefore(999L, Instant.now(), Duration.ZERO));
        assertThrows(
                IllegalArgumentException.class,
                () -> tokenBlacklistService.revokeAllUserTokensBefore(999L, Instant.now(), Duration.ofNanos(500)));
        assertThrows(
                IllegalArgumentException.class,
                () -> tokenBlacklistService.revokeAllUserTokensBefore(999L, Instant.now(), Duration.ofSeconds(-1)));

        // Fail-Closed khi dữ liệu mốc thu hồi trên Redis bị hỏng (không parse được sang số)
        String corruptedKey = RedisKeys.authUserRevokedBeforeKey(999_999L);
        redisTemplate.opsForValue().set(corruptedKey, "corrupted", Duration.ofSeconds(30));
        try {
            assertTrue(tokenBlacklistService.isUserTokenRevoked(999_999L, Instant.now()));
            assertTrue(tokenBlacklistService.isRevoked("any-jti", 999_999L, Instant.now()));
        } finally {
            redisTemplate.delete(corruptedKey);
        }
    }

    @Test
    void jwtAuthenticationFilter_shouldFailClosedWhenRedisIsUnavailable() throws Exception {
        TokenBlacklistService failingBlacklistService = mock(TokenBlacklistService.class);
        when(failingBlacklistService.isRevoked(anyString(), anyLong(), any(Instant.class)))
                .thenThrow(new QueryTimeoutException("Simulated Redis timeout"));

        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(jwtTokenProvider, failingBlacklistService);
        PortalUserDetails sampleUser = new PortalUserDetails(
                777L,
                "rev_it_redis_down",
                "",
                "Redis Down User",
                UserStatus.ACTIVE,
                List.of(Role.ROLE_CUSTOMER));
        String validToken = jwtTokenProvider.generateAccessToken(sampleUser);

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/auth/me");
        request.addHeader(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + validToken);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain filterChain = mock(FilterChain.class);

        try {
            filter.doFilter(request, response, filterChain);
            // Fail-Closed: Redis sập thì không nạp SecurityContext nhưng vẫn đẩy tiếp qua chain để trả 401
            assertNull(SecurityContextHolder.getContext().getAuthentication());
            verify(filterChain).doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private long registerViaApi(String username, String password, String fullName) throws Exception {
        RegisterRequest request = new RegisterRequest(username, password, fullName);
        MvcResult result = mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asLong();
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
        for (String jti : createdBlacklistJtis) {
            redisTemplate.delete(RedisKeys.authBlacklistKey(jti));
        }
        createdBlacklistJtis.clear();

        List<Long> userIds = jdbcTemplate.queryForList(
                "SELECT id FROM users WHERE username LIKE ?",
                Long.class,
                TEST_USERNAME_PREFIX + "%");
        for (Long userId : userIds) {
            redisTemplate.delete(RedisKeys.authUserRevokedBeforeKey(userId));
            Set<String> refreshKeys = redisTemplate.keys("portal:auth:refresh:" + userId + ":*");
            if (refreshKeys != null && !refreshKeys.isEmpty()) {
                redisTemplate.delete(refreshKeys);
            }
        }
        jdbcTemplate.update(
                "DELETE ur FROM user_roles ur JOIN users u ON ur.user_id = u.id WHERE u.username LIKE ?",
                TEST_USERNAME_PREFIX + "%");
        jdbcTemplate.update(
                "DELETE FROM users WHERE username LIKE ?",
                TEST_USERNAME_PREFIX + "%");
    }

    private record TokenPair(String accessToken, String refreshToken) {
    }
}
