package com.enterprise.portal.util;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Assigns a sanitized correlation trace ID to each HTTP request via SLF4J MDC and response header.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    public static final String TRACE_ID_HEADER = "X-Trace-Id";
    public static final String TRACE_ID_MDC_KEY = "traceId";
    private static final Pattern SAFE_TRACE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{4,64}$");

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain)
            throws ServletException, IOException {
        String previousTraceId = MDC.get(TRACE_ID_MDC_KEY);
        String traceId = resolveTraceId(request);
        MDC.put(TRACE_ID_MDC_KEY, traceId);
        response.setHeader(TRACE_ID_HEADER, traceId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            // Luôn dọn hoặc khôi phục MDC để tránh dính traceId giữa các request trên Tomcat thread pool
            if (previousTraceId != null) {
                MDC.put(TRACE_ID_MDC_KEY, previousTraceId);
            } else {
                MDC.remove(TRACE_ID_MDC_KEY);
            }
        }
    }

    /**
     * Extracts a safe client-provided trace ID or generates a new one when absent or invalid.
     */
    String resolveTraceId(HttpServletRequest request) {
        String incoming = request.getHeader(TRACE_ID_HEADER);
        // Chặn rõ \r\n trước khi strip() để chống Log Injection
        if (incoming != null && !incoming.contains("\r") && !incoming.contains("\n")) {
            String candidate = incoming.strip();
            if (SAFE_TRACE_ID_PATTERN.matcher(candidate).matches()) {
                return candidate;
            }
        }
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }
}
