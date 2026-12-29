package com.enterprise.portal.security;

import com.enterprise.portal.dto.response.ApiResponse;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.util.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Translates authorization failures at the Spring Security filter boundary into HTTP 403 {@code ApiResponse} JSON payloads.
 */
@Component
@RequiredArgsConstructor
public class RestAccessDeniedHandler implements AccessDeniedHandler {

    private static final Logger log = LoggerFactory.getLogger(RestAccessDeniedHandler.class);

    private final ObjectMapper objectMapper;

    @Override
    public void handle(
            HttpServletRequest request,
            HttpServletResponse response,
            AccessDeniedException accessDeniedException)
            throws IOException {
        log.warn("Access denied: method={}, uri={}, principal={}, traceId={}",
                request.getMethod(),
                request.getRequestURI(),
                resolvePrincipalName(request),
                MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY));
        if (response.isCommitted()) {
            return;
        }
        // filter security chạy ngoài DispatcherServlet nên ghi trực tiếp ApiResponse JSON thay vì qua GlobalExceptionHandler
        response.setStatus(ErrorCode.FORBIDDEN.getHttpStatus().value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        objectMapper.writeValue(response.getWriter(), ApiResponse.error(ErrorCode.FORBIDDEN));
    }

    private static String resolvePrincipalName(HttpServletRequest request) {
        if (request.getUserPrincipal() != null) {
            return request.getUserPrincipal().getName();
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getName() != null) {
            return authentication.getName();
        }
        return "anonymous";
    }
}
