package com.enterprise.portal.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.config.JwtProperties;
import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.entity.mysql.User;
import com.enterprise.portal.entity.mysql.UserStatus;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.UserRepository;
import com.enterprise.portal.util.TraceIdFilter;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Integration and unit tests verifying stateless JWT issuance, BCrypt registration/login,
 * {@code SecurityFilterChain} enforcement, and JSON 401/403 error responses.
 */
@SpringBootTest
@AutoConfigureMockMvc
class JwtAuthenticationFlowTest {

    private static final String TEST_USERNAME_PREFIX = "auth_it_";

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final JwtProperties jwtProperties;
    private final JwtTokenProvider jwtTokenProvider;
    private final CustomUserDetailsService customUserDetailsService;
    private final RestAccessDeniedHandler accessDeniedHandler;
    private final UserRepository userRepository;
    private final StringRedisTemplate redisTemplate;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    JwtAuthenticationFlowTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            JwtProperties jwtProperties,
            JwtTokenProvider jwtTokenProvider,
            CustomUserDetailsService customUserDetailsService,
            RestAccessDeniedHandler accessDeniedHandler,
            UserRepository userRepository,
            StringRedisTemplate redisTemplate,
            JdbcTemplate jdbcTemplate) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.jwtProperties = jwtProperties;
        this.jwtTokenProvider = jwtTokenProvider;
        this.customUserDetailsService = customUserDetailsService;
        this.accessDeniedHandler = accessDeniedHandler;
        this.userRepository = userRepository;
        this.redisTemplate = redisTemplate;
        this.jdbcTemplate = jdbcTemplate;
    }

    @BeforeEach
    void setUp() {
        cleanupTestUsers();
    }

    @AfterEach
    void tearDown() {
        cleanupTestUsers();
    }

    @Test
    void jwtTokenProvider_shouldIssueValidateAndRejectTamperedOrExpiredTokens() {
        // 1. Phát hành access token hợp lệ và xác minh các claim chuẩn (uid, sub, roles, jti, exp)
        PortalUserDetails userDetails = new PortalUserDetails(
                42L,
                "auth_it_token_user",
                "",
                "Token User",
                UserStatus.ACTIVE,
                List.of(Role.ROLE_CUSTOMER, Role.ROLE_STAFF));

        String token = jwtTokenProvider.generateAccessToken(userDetails);
        JwtClaimsPayload claims = jwtTokenProvider.parseAndValidate(token);

        assertEquals(42L, claims.userId());
        assertEquals("auth_it_token_user", claims.username());
        assertEquals(List.of(Role.ROLE_CUSTOMER, Role.ROLE_STAFF), claims.roles());
        assertNotNull(claims.tokenId());
        assertFalse(claims.tokenId().isBlank());
        assertTrue(claims.expiresAt().isAfter(Instant.now()));

        // 2. Sửa ký tự kế cuối của chữ ký (tránh ký tự cuối cùng vì chữ ký HS256 256-bit dư 2 padding bit Base64url)
        int tamperIndex = token.length() - 2;
        char targetChar = token.charAt(tamperIndex);
        String tamperedToken = token.substring(0, tamperIndex)
                + (targetChar == 'A' ? 'B' : 'A')
                + token.substring(tamperIndex + 1);
        BusinessException tamperedEx = assertThrows(
                BusinessException.class,
                () -> jwtTokenProvider.parseAndValidate(tamperedToken));
        assertEquals(ErrorCode.INVALID_TOKEN, tamperedEx.getErrorCode());

        // 3. Token đã hết hạn -> phải bị từ chối với INVALID_TOKEN (không dùng Thread.sleep)
        SecretKey key = Keys.hmacShaKeyFor(Decoders.BASE64.decode(jwtProperties.secret().strip()));
        String expiredToken = Jwts.builder()
                .id(UUID.randomUUID().toString())
                .issuer(jwtProperties.issuer().strip())
                .subject("auth_it_expired")
                .claim(JwtTokenProvider.CLAIM_USER_ID, 42L)
                .claim(JwtTokenProvider.CLAIM_ROLES, List.of(Role.ROLE_CUSTOMER))
                .issuedAt(Date.from(Instant.now().minusSeconds(120)))
                .expiration(Date.from(Instant.now().minusSeconds(60)))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        BusinessException expiredEx = assertThrows(
                BusinessException.class,
                () -> jwtTokenProvider.parseAndValidate(expiredToken));
        assertEquals(ErrorCode.INVALID_TOKEN, expiredEx.getErrorCode());

        // 4. Token ký đúng signingKey nhưng sai issuer -> phải bị requireIssuer(...) từ chối
        String wrongIssuerToken = Jwts.builder()
                .id(UUID.randomUUID().toString())
                .issuer("untrusted-issuer")
                .subject("auth_it_wrong_issuer")
                .claim(JwtTokenProvider.CLAIM_USER_ID, 42L)
                .claim(JwtTokenProvider.CLAIM_ROLES, List.of(Role.ROLE_CUSTOMER))
                .issuedAt(Date.from(Instant.now()))
                .expiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        BusinessException wrongIssuerEx = assertThrows(
                BusinessException.class,
                () -> jwtTokenProvider.parseAndValidate(wrongIssuerToken));
        assertEquals(ErrorCode.INVALID_TOKEN, wrongIssuerEx.getErrorCode());

        // 5. Secret ngắn hơn 32 byte (256-bit) -> Fail-Fast ngay trong constructor
        String shortSecretBase64 = Base64.getEncoder().encodeToString("too-short-key".getBytes());
        JwtProperties weakProperties = new JwtProperties(shortSecretBase64, 60_000L, 604_800_000L, "enterprise-order-portal");
        assertThrows(IllegalArgumentException.class, () -> new JwtTokenProvider(weakProperties));
    }

    @Test
    void register_shouldPersistBcryptHashAndRejectDuplicateUsername() throws Exception {
        // 1. Đăng ký với username có chữ hoa -> chuẩn hóa lowercase, gán ROLE_CUSTOMER, không lộ passwordHash
        RegisterRequest registerRequest = new RegisterRequest("Auth_It_Alice", "StrongPass123!", "Alice Nguyen");

        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(registerRequest)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.username").value("auth_it_alice"))
                .andExpect(jsonPath("$.data.fullName").value("Alice Nguyen"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.roles[0]").value(Role.ROLE_CUSTOMER))
                .andExpect(jsonPath("$.data.passwordHash").doesNotExist());

        // 2. Xác minh mật khẩu lưu dưới MySQL đã được băm BCrypt ($2a/$2b/$2y)
        User persisted = userRepository.findWithRolesByUsername("auth_it_alice").orElseThrow();
        assertNotEquals("StrongPass123!", persisted.getPasswordHash());
        assertTrue(persisted.getPasswordHash().startsWith("$2"));

        // 3. Đăng ký lại cùng username -> trả HTTP 409 DUPLICATE_USERNAME
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(registerRequest)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.DUPLICATE_USERNAME.getCode()));
    }

    @Test
    void login_shouldReturnBearerJwtAndEnforceCredentialsAndAccountStatus() throws Exception {
        // 1. Đăng ký và đăng nhập thành công -> nhận Bearer Access Token
        registerViaApi("auth_it_bob", "BobSecret123!", "Bob Tran");

        LoginRequest validLogin = new LoginRequest("AUTH_IT_BOB", "BobSecret123!");
        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(validLogin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.data.expiresInSeconds").value(jwtTokenProvider.getAccessTokenExpirationSeconds()))
                .andExpect(jsonPath("$.data.user.username").value("auth_it_bob"))
                .andReturn();

        JsonNode loginJson = objectMapper.readTree(loginResult.getResponse().getContentAsString());
        assertFalse(loginJson.path("data").path("accessToken").asString().isBlank());

        // 2. Sai mật khẩu và username không tồn tại đều trả cùng 401 INVALID_CREDENTIALS (chống User Enumeration)
        LoginRequest wrongPassword = new LoginRequest("auth_it_bob", "WrongPass999!");
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(wrongPassword)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_CREDENTIALS.getCode()));

        LoginRequest unknownUser = new LoginRequest("auth_it_nobody", "AnyPass123!");
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(unknownUser)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_CREDENTIALS.getCode()));

        // 3. Khóa tài khoản dưới MySQL -> đăng nhập trả 403 ACCOUNT_DISABLED
        jdbcTemplate.update("UPDATE users SET status = 'LOCKED' WHERE username = ?", "auth_it_bob");
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(validLogin)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.ACCOUNT_DISABLED.getCode()));
    }

    @Test
    void protectedEndpoints_shouldEnforceStatelessJwtAndReturnApiResponse401() throws Exception {
        // 1. Không có header Authorization -> RestAuthenticationEntryPoint trả 401 JSON kèm traceId từ TraceIdFilter
        mockMvc.perform(get("/api/v1/auth/me")
                        .header(TraceIdFilter.TRACE_ID_HEADER, "trace-sec-401"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()))
                .andExpect(jsonPath("$.traceId").value("trace-sec-401"));

        // 2. Bearer token hỏng -> filter xóa SecurityContext, EntryPoint trả 401 chuẩn ApiResponse
        mockMvc.perform(get("/api/v1/auth/me")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer invalid.jwt.token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

        // 3. Token hợp lệ -> truy cập /api/v1/auth/me thành công, hoàn toàn stateless (không sinh JSESSIONID)
        registerViaApi("auth_it_charlie", "CharliePass123!", "Charlie Le");
        String accessToken = loginAndExtractToken("auth_it_charlie", "CharliePass123!");

        MvcResult meResult = mockMvc.perform(get("/api/v1/auth/me")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + accessToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.username").value("auth_it_charlie"))
                .andExpect(jsonPath("$.data.fullName").value("Charlie Le"))
                .andExpect(jsonPath("$.data.roles[0]").value(Role.ROLE_CUSTOMER))
                .andReturn();

        assertNull(meResult.getResponse().getCookie("JSESSIONID"));
        assertNull(meResult.getRequest().getSession(false));

        // 4. Endpoint permitAll (/login) vẫn chạy bình thường ngay cả khi client gửi kèm Bearer token cũ/hỏng
        LoginRequest loginRequest = new LoginRequest("auth_it_charlie", "CharliePass123!");
        mockMvc.perform(post("/api/v1/auth/login")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer stale.broken.token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty());

        // 5. Endpoint nghiệp vụ thật (/api/v1/products) bị khóa mặc định khi thiếu token và mở khi có Bearer hợp lệ
        mockMvc.perform(get("/api/v1/products"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));

        mockMvc.perform(get("/api/v1/products")
                        .header(JwtAuthenticationFilter.AUTHORIZATION_HEADER, "Bearer " + accessToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    void restAccessDeniedHandler_shouldWriteStandard403ApiResponseWithTraceId() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("DELETE", "/api/v1/products/1");
        MockHttpServletResponse response = new MockHttpServletResponse();

        // Nạp traceId vào MDC giống TraceIdFilter và luôn dọn sạch trong finally
        MDC.put(TraceIdFilter.TRACE_ID_MDC_KEY, "trace-sec-403");
        try {
            accessDeniedHandler.handle(request, response, new AccessDeniedException("internal role detail"));
        } finally {
            MDC.remove(TraceIdFilter.TRACE_ID_MDC_KEY);
        }

        assertEquals(403, response.getStatus());
        assertNotNull(response.getContentType());
        assertTrue(response.getContentType().startsWith(MediaType.APPLICATION_JSON_VALUE));

        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertFalse(body.path("success").asBoolean());
        assertEquals(ErrorCode.FORBIDDEN.getCode(), body.path("code").asString());
        assertEquals("trace-sec-403", body.path("traceId").asString());
        // Không lộ message thô của AccessDeniedException ra JSON client
        assertFalse(body.path("message").asString().contains("internal role detail"));
    }

    @Test
    void customUserDetailsService_shouldLoadUserAndRolesInSingleQueryOutsideOsiv() throws Exception {
        registerViaApi("auth_it_dana", "DanaPass123!", "Dana Pham");

        // Gọi ngoài transaction với open-in-view=false: @EntityGraph nạp đủ roles mà không nổ LazyInitializationException
        UserDetails loaded = customUserDetailsService.loadUserByUsername("  AUTH_IT_DANA  ");
        assertTrue(loaded instanceof PortalUserDetails);
        assertEquals("auth_it_dana", loaded.getUsername());
        assertTrue(loaded.getAuthorities().stream()
                .anyMatch(authority -> Role.ROLE_CUSTOMER.equals(authority.getAuthority())));

        assertThrows(
                UsernameNotFoundException.class,
                () -> customUserDetailsService.loadUserByUsername("auth_it_missing"));
    }

    private void registerViaApi(String username, String password, String fullName) throws Exception {
        RegisterRequest request = new RegisterRequest(username, password, fullName);
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated());
    }

    private String loginAndExtractToken(String username, String password) throws Exception {
        LoginRequest request = new LoginRequest(username, password);
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        return root.path("data").path("accessToken").asString();
    }

    private void cleanupTestUsers() {
        // Dọn luôn các Redis refresh token key phát sinh từ luồng login để Redis local không tồn key rác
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
    }
}
