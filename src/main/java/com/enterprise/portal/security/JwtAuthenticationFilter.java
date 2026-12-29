package com.enterprise.portal.security;

import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.util.TraceIdFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Stateless servlet filter extracting Bearer JWT tokens and populating {@code SecurityContextHolder}.
 * Intentionally instantiated inside {@code SecurityConfig} rather than registered as a global servlet bean
 * to prevent duplicate filter registration.
 */
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthenticationFilter.class);

    public static final String AUTHORIZATION_HEADER = "Authorization";
    public static final String BEARER_PREFIX = "Bearer ";

    private final JwtTokenProvider jwtTokenProvider;
    private final TokenBlacklistService tokenBlacklistService;

    public JwtAuthenticationFilter(
            JwtTokenProvider jwtTokenProvider,
            TokenBlacklistService tokenBlacklistService) {
        if (jwtTokenProvider == null) {
            throw new IllegalArgumentException("jwtTokenProvider must not be null");
        }
        if (tokenBlacklistService == null) {
            throw new IllegalArgumentException("tokenBlacklistService must not be null");
        }
        this.jwtTokenProvider = jwtTokenProvider;
        this.tokenBlacklistService = tokenBlacklistService;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain)
            throws ServletException, IOException {
        String authHeader = request.getHeader(AUTHORIZATION_HEADER);

        if (authHeader == null || !authHeader.startsWith(BEARER_PREFIX)) {
            filterChain.doFilter(request, response);
            return;
        }

        // chỉ nạp JWT khi SecurityContext còn trống để không ghi đè Authentication đã có sẵn
        if (SecurityContextHolder.getContext().getAuthentication() == null) {
            String token = authHeader.substring(BEARER_PREFIX.length()).strip();

            try {
                JwtClaimsPayload claims = jwtTokenProvider.parseAndValidate(token);
                if (tokenBlacklistService.isRevoked(claims.tokenId(), claims.userId(), claims.issuedAt())) {
                    throw new BusinessException(ErrorCode.INVALID_TOKEN, "Token has been revoked");
                }

                PortalUserDetails principal = PortalUserDetails.fromJwtClaims(claims);
                UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                        principal,
                        null,
                        principal.getAuthorities());
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));

                // Tạo SecurityContext mới thay vì sửa trực tiếp context cũ để tránh race condition khi async dispatch
                SecurityContext context = SecurityContextHolder.createEmptyContext();
                context.setAuthentication(authentication);
                SecurityContextHolder.setContext(context);
            } catch (BusinessException ex) {
                // xóa context rồi cho filterChain đi tiếp để Spring Security quyết định 401 tại EntryPoint (hoặc cho qua nếu endpoint là permitAll)
                SecurityContextHolder.clearContext();
                log.warn(
                        "JWT authentication rejected: method={}, uri={}, code={}, traceId={}",
                        request.getMethod(),
                        request.getRequestURI(),
                        ex.getErrorCode().getCode(),
                        MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY));
            } catch (DataAccessException ex) {
                // fail-closed: từ chối xác thực khi Redis lỗi để token đã thu hồi không lọt qua
                SecurityContextHolder.clearContext();
                log.error(
                        "JWT revocation check failed due to Redis error (fail-closed): method={}, uri={}, traceId={}",
                        request.getMethod(),
                        request.getRequestURI(),
                        MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY),
                        ex);
            }
        }

        filterChain.doFilter(request, response);
    }
}
