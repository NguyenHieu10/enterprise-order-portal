package com.enterprise.portal.security;

import com.enterprise.portal.aop.RateLimitAspect;
import com.enterprise.portal.aop.RateLimitStore;
import com.enterprise.portal.util.RedisKeys;
import com.enterprise.portal.util.TraceIdFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Servlet filter applying per-IP rate limiting to Backoffice form login ({@code POST /admin/login})
 * before Spring Security's {@code UsernamePasswordAuthenticationFilter} executes BCrypt verification.
 */
public class AdminLoginRateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AdminLoginRateLimitFilter.class);
    private static final String LOGIN_PATH = "/admin/login";
    private static final String ENDPOINT_KEY = "admin.login";
    private static final int MAX_ATTEMPTS = 10;
    private static final Duration WINDOW = Duration.ofSeconds(60);

    private final RateLimitStore rateLimitStore;

    public AdminLoginRateLimitFilter(RateLimitStore rateLimitStore) {
        if (rateLimitStore == null) {
            throw new IllegalArgumentException("rateLimitStore must not be null");
        }
        this.rateLimitStore = rateLimitStore;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain)
            throws ServletException, IOException {
        if (HttpMethod.POST.matches(request.getMethod()) && LOGIN_PATH.equals(request.getRequestURI())) {
            String clientIp = RateLimitAspect.sanitizeSegment(RateLimitAspect.extractClientIp(request));
            String bucketKey = RedisKeys.rateLimitKey(ENDPOINT_KEY, "ip-" + clientIp);

            if (!rateLimitStore.tryAcquire(bucketKey, MAX_ATTEMPTS, WINDOW)) {
                log.warn("Admin login rate limit exceeded: clientIp={}, traceId={}",
                        clientIp, MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY));
                response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
                response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(WINDOW.toSeconds()));
                response.setContentType(MediaType.TEXT_PLAIN_VALUE);
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.getWriter().write("Too many login attempts, please retry later");
                return;
            }
        }
        filterChain.doFilter(request, response);
    }
}
