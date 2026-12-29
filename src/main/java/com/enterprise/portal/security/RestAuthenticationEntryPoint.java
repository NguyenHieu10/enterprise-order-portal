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
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Translates unauthenticated Spring Security filter errors into HTTP 401 {@code ApiResponse} JSON payloads.
 */
@Component
@RequiredArgsConstructor
public class RestAuthenticationEntryPoint implements AuthenticationEntryPoint {

    private static final Logger log = LoggerFactory.getLogger(RestAuthenticationEntryPoint.class);

    private final ObjectMapper objectMapper;

    @Override
    public void commence(
            HttpServletRequest request,
            HttpServletResponse response,
            AuthenticationException authException)
            throws IOException {
        log.warn("Unauthenticated request rejected: method={}, uri={}, traceId={}",
                request.getMethod(),
                request.getRequestURI(),
                MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY));
        if (response.isCommitted()) {
            return;
        }
        // filter security chạy ngoài DispatcherServlet nên ghi trực tiếp ApiResponse JSON thay vì qua GlobalExceptionHandler
        response.setStatus(ErrorCode.UNAUTHORIZED.getHttpStatus().value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        objectMapper.writeValue(response.getWriter(), ApiResponse.error(ErrorCode.UNAUTHORIZED));
    }
}
