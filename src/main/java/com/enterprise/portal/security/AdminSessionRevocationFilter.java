package com.enterprise.portal.security;

import com.enterprise.portal.util.TraceIdFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Invalidates existing Backoffice SSR {@link HttpSession} instances on {@code /admin/**} as soon as an
 * administrator locks the user account ({@code portal:auth:revoked-before:{userId}} in Redis).
 */
public class AdminSessionRevocationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AdminSessionRevocationFilter.class);
    private static final String ADMIN_PREFIX = "/admin/";
    private static final String LOGIN_PATH = "/admin/login";
    private static final String FORBIDDEN_PATH = "/admin/403";
    private static final String SESSION_TOKEN_PATH = "/admin/session-token";

    private final TokenBlacklistService tokenBlacklistService;

    public AdminSessionRevocationFilter(TokenBlacklistService tokenBlacklistService) {
        if (tokenBlacklistService == null) {
            throw new IllegalArgumentException("tokenBlacklistService must not be null");
        }
        this.tokenBlacklistService = tokenBlacklistService;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain)
            throws ServletException, IOException {
        String uri = request.getRequestURI();
        if (uri == null
                || !uri.startsWith(ADMIN_PREFIX)
                || LOGIN_PATH.equals(uri)
                || FORBIDDEN_PATH.equals(uri)
                || SESSION_TOKEN_PATH.equals(uri)) {
            filterChain.doFilter(request, response);
            return;
        }

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof PortalUserDetails principal) {
            HttpSession session = request.getSession(false);
            Instant sessionCreatedAt = session != null
                    ? Instant.ofEpochMilli(session.getCreationTime())
                    : Instant.EPOCH;

            boolean revoked;
            try {
                // Tái sử dụng đúng mốc portal:auth:revoked-before:{userId} để đá phiên SSR cũ ngay khi tài khoản bị khóa
                revoked = tokenBlacklistService.isUserTokenRevoked(principal.getUserId(), sessionCreatedAt);
            } catch (DataAccessException ex) {
                log.error(
                        "Admin SSR session revocation check failed due to Redis error (fail-closed): userId={}, uri={}, traceId={}",
                        principal.getUserId(), uri, MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY), ex);
                revoked = true;
            }

            if (revoked) {
                log.warn("Invalidating revoked backoffice session: userId={}, uri={}, traceId={}",
                        principal.getUserId(), uri, MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY));
                if (session != null) {
                    session.invalidate();
                }
                SecurityContextHolder.clearContext();
                response.sendRedirect(LOGIN_PATH);
                return;
            }
        }

        filterChain.doFilter(request, response);
    }
}
