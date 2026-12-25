package com.enterprise.portal.controller.view;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.dto.request.LoginRequest;
import com.enterprise.portal.dto.request.RegisterRequest;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.entity.mysql.Role;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.util.RedisKeys;
import java.math.BigDecimal;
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
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

/**
 * Integration tests verifying dual {@code SecurityFilterChain} isolation, Thymeleaf Backoffice login/logout,
 * CSRF protection, RBAC, Security Headers (CSP & {@code X-Frame-Options}), and Stored XSS escaping.
 */
@SpringBootTest
@AutoConfigureMockMvc
class AdminBackofficeSecurityTest {

    private static final String TEST_USERNAME_PREFIX = "ui_it_";
    private static final String TEST_SKU_PREFIX = "UI-IT-";
    private static final String TEST_PASSWORD = "PortalUser#2026";

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final ProductRepository productRepository;
    private final StringRedisTemplate redisTemplate;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    AdminBackofficeSecurityTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            ProductRepository productRepository,
            StringRedisTemplate redisTemplate,
            JdbcTemplate jdbcTemplate) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.productRepository = productRepository;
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
    void unauthenticatedAccess_toAdminDashboard_shouldRedirectToLoginAndEmitSecurityHeaders() throws Exception {
        mockMvc.perform(get("/admin/dashboard"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", endsWith("/admin/login")));

        mockMvc.perform(get("/admin/login"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(header().string(
                        "Content-Security-Policy",
                        allOf(containsString("default-src 'self'"), containsString("frame-ancestors 'none'"))))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "strict-origin-when-cross-origin"))
                .andExpect(content().string(containsString("action=\"/admin/login\"")))
                .andExpect(content().string(containsString("name=\"_csrf\"")))
                .andExpect(content().string(containsString("meta name=\"_csrf\"")));
    }

    @Test
    void formLogin_shouldRequireCsrfAndAuthenticateValidStaffCredentials() throws Exception {
        String staffUsername = TEST_USERNAME_PREFIX + "staff_login";
        registerUserWithRole(staffUsername, TEST_PASSWORD, "Staff Login Operator", Role.ROLE_STAFF);

        // Thiếu CSRF token phải bị Spring Security chặn 403 trên form Backoffice
        mockMvc.perform(post("/admin/login")
                        .param("username", staffUsername)
                        .param("password", TEST_PASSWORD))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/admin/login")
                        .with(csrf())
                        .param("username", staffUsername)
                        .param("password", "WrongPassword#999"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/login?error"));

        mockMvc.perform(get("/admin/login").param("error", ""))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Invalid username or password.")));

        MockHttpSession session = loginViaForm(staffUsername, TEST_PASSWORD);
        assertThat(session).isNotNull();
        assertThat(session.isInvalid()).isFalse();
    }

    @Test
    void backofficeRbac_shouldDenyCustomerWith403AndRenderAdminOnlyControlsSelectively() throws Exception {
        String customerUser = TEST_USERNAME_PREFIX + "customer_rbac";
        String staffUser = TEST_USERNAME_PREFIX + "staff_rbac";
        String adminUser = TEST_USERNAME_PREFIX + "admin_rbac";

        registerUserWithRole(customerUser, TEST_PASSWORD, "Regular Customer", null);
        registerUserWithRole(staffUser, TEST_PASSWORD, "Operations Staff", Role.ROLE_STAFF);
        registerUserWithRole(adminUser, TEST_PASSWORD, "Portal Admin", Role.ROLE_ADMIN);

        MockHttpSession customerSession = loginViaForm(customerUser, TEST_PASSWORD);
        mockMvc.perform(get("/admin/dashboard").session(customerSession))
                .andExpect(status().isForbidden())
                .andExpect(forwardedUrl("/admin/403"));
        mockMvc.perform(get("/admin/403").session(customerSession))
                .andExpect(status().isForbidden())
                .andExpect(content().string(containsString("Access Denied")))
                .andExpect(content().string(containsString("Regular Customer")));
        // ROLE_CUSTOMER truy cập /admin/login không được redirect ngược sang /admin/dashboard
        mockMvc.perform(get("/admin/login").session(customerSession))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Sign in with your Admin or Staff account")));

        MockHttpSession staffSession = loginViaForm(staffUser, TEST_PASSWORD);
        mockMvc.perform(get("/admin/dashboard").session(staffSession))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Operations Staff")))
                .andExpect(content().string(not(containsString("Admin Controls"))));
        mockMvc.perform(get("/admin/products").session(staffSession))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Product Catalog")));
        mockMvc.perform(get("/admin/orders").session(staffSession))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Order Operations")));
        mockMvc.perform(get("/admin/login").session(staffSession))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/dashboard"));

        MockHttpSession adminSession = loginViaForm(adminUser, TEST_PASSWORD);
        mockMvc.perform(get("/admin/dashboard").session(adminSession))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Portal Admin")))
                .andExpect(content().string(containsString("Admin Controls")));
    }

    @Test
    void thymeleafOutputEncoding_shouldEscapeStoredXssInUserFullNameAndProductName() throws Exception {
        String xssStaff = TEST_USERNAME_PREFIX + "xss_staff";
        String maliciousFullName = "<script>alert('xss-user')</script>";
        String maliciousProductName = "<img src=x onerror=alert('xss-prod')>";

        registerUserWithRole(xssStaff, TEST_PASSWORD, maliciousFullName, Role.ROLE_STAFF);
        seedProduct(
                TEST_SKU_PREFIX + "XSS-001",
                maliciousProductName,
                "Security",
                "199.00",
                10,
                ProductStatus.ACTIVE);

        MockHttpSession staffSession = loginViaForm(xssStaff, TEST_PASSWORD);
        mockMvc.perform(get("/admin/dashboard").session(staffSession))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString(maliciousFullName))))
                .andExpect(content().string(not(containsString("<img src=x onerror="))))
                .andExpect(content().string(containsString("&lt;script&gt;alert(")))
                .andExpect(content().string(containsString("&lt;img src=x onerror=alert(")));
    }

    @Test
    void logout_shouldRequirePostWithCsrfAndInvalidateSession() throws Exception {
        String staffUser = TEST_USERNAME_PREFIX + "staff_logout";
        registerUserWithRole(staffUser, TEST_PASSWORD, "Logout Tester", Role.ROLE_STAFF);

        MockHttpSession staffSession = loginViaForm(staffUser, TEST_PASSWORD);

        // GET /admin/logout không được phép hủy phiên (chống Logout CSRF qua thẻ <img>)
        mockMvc.perform(get("/admin/logout").session(staffSession))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/admin/dashboard").session(staffSession))
                .andExpect(status().isOk());

        // POST /admin/logout thiếu CSRF bị chặn 403
        mockMvc.perform(post("/admin/logout").session(staffSession))
                .andExpect(status().isForbidden());

        // POST /admin/logout kèm CSRF phải hủy session và chuyển về /admin/login?logout
        mockMvc.perform(post("/admin/logout").session(staffSession).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/login?logout"));
        assertThat(staffSession.isInvalid()).isTrue();

        mockMvc.perform(get("/admin/dashboard"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", endsWith("/admin/login")));
    }

    @Test
    void apiSecurityChain_shouldStayCompletelyStatelessAndNeverRedirectToAdminLogin() throws Exception {
        MvcResult unauthorizedResult = mockMvc.perform(get("/api/v1/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andReturn();
        assertThat(unauthorizedResult.getRequest().getSession(false)).isNull();
        assertThat(unauthorizedResult.getResponse().getCookie("JSESSIONID")).isNull();

        String apiUser = TEST_USERNAME_PREFIX + "api_stateless";
        registerUserWithRole(apiUser, TEST_PASSWORD, "Stateless Api User", null);

        // Chain 1 (/api/**) không áp CSRF nên POST /api/v1/auth/login JSON không cần CSRF token
        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(apiUser, TEST_PASSWORD))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty())
                .andReturn();
        assertThat(loginResult.getRequest().getSession(false)).isNull();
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
            redisTemplate.delete("portal:auth:revoked-before:" + userId);
            Set<String> refreshKeys = redisTemplate.keys("portal:auth:refresh:" + userId + ":*");
            if (refreshKeys != null && !refreshKeys.isEmpty()) {
                redisTemplate.delete(refreshKeys);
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
