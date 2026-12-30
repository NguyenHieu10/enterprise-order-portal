package com.enterprise.portal.exception;

import com.enterprise.portal.dto.response.ApiResponse;
import com.enterprise.portal.dto.response.FieldErrorDetail;
import com.enterprise.portal.util.TraceIdFilter;
import jakarta.persistence.OptimisticLockException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Centralized REST exception translator converting domain, validation, and unexpected errors into {@link ApiResponse}.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private static final Comparator<FieldErrorDetail> FIELD_ERROR_ORDER = Comparator.comparing(FieldErrorDetail::field)
            .thenComparing(FieldErrorDetail::message);

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Void>> handleBusinessException(
            BusinessException ex,
            HttpServletRequest request) {
        ErrorCode errorCode = ex.getErrorCode();
        String traceId = currentTraceId();
        // Chỉ log ERROR kèm stack trace cho lỗi 5xx; lỗi nghiệp vụ 4xx chỉ log WARN để tránh spam alert
        if (errorCode.getHttpStatus().is5xxServerError()) {
            log.error("Business server error: method={}, uri={}, code={}, traceId={}, message={}",
                    request.getMethod(), request.getRequestURI(), errorCode.getCode(), traceId, ex.getMessage(), ex);
        } else {
            log.warn("Business error: method={}, uri={}, code={}, traceId={}, message={}",
                    request.getMethod(), request.getRequestURI(), errorCode.getCode(), traceId, ex.getMessage());
        }
        return ResponseEntity.status(errorCode.getHttpStatus())
                .body(ApiResponse.error(errorCode, ex.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<List<FieldErrorDetail>>> handleValidationException(
            MethodArgumentNotValidException ex,
            HttpServletRequest request) {
        List<FieldErrorDetail> errors = new ArrayList<>();
        for (FieldError fieldError : ex.getBindingResult().getFieldErrors()) {
            errors.add(new FieldErrorDetail(fieldError.getField(), normalizeMessage(fieldError.getDefaultMessage())));
        }
        for (ObjectError globalError : ex.getBindingResult().getGlobalErrors()) {
            errors.add(new FieldErrorDetail(globalError.getObjectName(),
                    normalizeMessage(globalError.getDefaultMessage())));
        }
        errors.sort(FIELD_ERROR_ORDER);

        log.warn("Validation failed: method={}, uri={}, errorCount={}, traceId={}",
                request.getMethod(), request.getRequestURI(), errors.size(), currentTraceId());
        return ResponseEntity.status(ErrorCode.VALIDATION_ERROR.getHttpStatus())
                .body(ApiResponse.error(
                        ErrorCode.VALIDATION_ERROR,
                        ErrorCode.VALIDATION_ERROR.getDefaultMessage(),
                        List.copyOf(errors)));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<List<FieldErrorDetail>>> handleConstraintViolation(
            ConstraintViolationException ex,
            HttpServletRequest request) {
        Set<ConstraintViolation<?>> violations =
                ex.getConstraintViolations() != null ? ex.getConstraintViolations() : Set.of();
        List<FieldErrorDetail> errors = violations.stream()
                .map(violation -> new FieldErrorDetail(
                        extractFieldName(violation),
                        normalizeMessage(violation.getMessage())))
                .sorted(FIELD_ERROR_ORDER)
                .toList();

        log.warn("Constraint violation: method={}, uri={}, errorCount={}, traceId={}",
                request.getMethod(), request.getRequestURI(), errors.size(), currentTraceId());
        return ResponseEntity.status(ErrorCode.VALIDATION_ERROR.getHttpStatus())
                .body(ApiResponse.error(
                        ErrorCode.VALIDATION_ERROR,
                        ErrorCode.VALIDATION_ERROR.getDefaultMessage(),
                        errors));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleUnreadableBody(
            HttpMessageNotReadableException ex,
            HttpServletRequest request) {
        Throwable cause = ex.getMostSpecificCause();
        log.warn("Unreadable request body: method={}, uri={}, traceId={}, cause={}",
                request.getMethod(), request.getRequestURI(), currentTraceId(), cause.getClass().getSimpleName());
        // Trả message mặc định chung, tuyệt đối không lộ chi tiết Jackson hay tên class nội bộ ra client
        return ResponseEntity.status(ErrorCode.INVALID_REQUEST_BODY.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.INVALID_REQUEST_BODY));
    }

    @ExceptionHandler({
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class
    })
    public ResponseEntity<ApiResponse<Void>> handleBadRequestParameters(
            Exception ex,
            HttpServletRequest request) {
        String message;
        if (ex instanceof MethodArgumentTypeMismatchException mismatch) {
            message = "Invalid value for parameter '" + mismatch.getName() + "'";
        } else if (ex instanceof MissingServletRequestParameterException missing) {
            message = "Required parameter '" + missing.getParameterName() + "' is missing";
        } else {
            message = ErrorCode.VALIDATION_ERROR.getDefaultMessage();
        }
        log.warn("Bad request parameter: method={}, uri={}, traceId={}, detail={}",
                request.getMethod(), request.getRequestURI(), currentTraceId(), message);
        return ResponseEntity.status(ErrorCode.VALIDATION_ERROR.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.VALIDATION_ERROR, message));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleAccessDenied(
            AccessDeniedException ex,
            HttpServletRequest request) {
        // Bắt riêng AccessDeniedException/AuthorizationDeniedException từ @PreAuthorize để không bị Exception.class nuốt thành HTTP 500
        log.warn("Access denied: method={}, uri={}, principal={}, traceId={}",
                request.getMethod(), request.getRequestURI(), resolvePrincipalName(request), currentTraceId());
        return ResponseEntity.status(ErrorCode.FORBIDDEN.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.FORBIDDEN));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoResourceFound(
            NoResourceFoundException ex,
            HttpServletRequest request) {
        log.warn("Resource not found: method={}, uri={}, traceId={}",
                request.getMethod(), request.getRequestURI(), currentTraceId());
        return ResponseEntity.status(ErrorCode.RESOURCE_NOT_FOUND.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.RESOURCE_NOT_FOUND));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodNotAllowed(
            HttpRequestMethodNotSupportedException ex,
            HttpServletRequest request) {
        log.warn("Method not allowed: method={}, uri={}, traceId={}",
                request.getMethod(), request.getRequestURI(), currentTraceId());
        return ResponseEntity.status(ErrorCode.METHOD_NOT_ALLOWED.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.METHOD_NOT_ALLOWED));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleUnsupportedMediaType(
            HttpMediaTypeNotSupportedException ex,
            HttpServletRequest request) {
        log.warn("Unsupported media type: method={}, uri={}, contentType={}, traceId={}",
                request.getMethod(), request.getRequestURI(), request.getContentType(), currentTraceId());
        return ResponseEntity.status(ErrorCode.UNSUPPORTED_MEDIA_TYPE.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.UNSUPPORTED_MEDIA_TYPE));
    }

    @ExceptionHandler({
            ObjectOptimisticLockingFailureException.class,
            OptimisticLockException.class
    })
    public ResponseEntity<ApiResponse<Void>> handleOptimisticLockConflict(
            Exception ex,
            HttpServletRequest request) {
        // Dịch xung đột @Version (vd sửa sản phẩm đúng lúc có đơn hàng trừ tồn kho) sang 409 để client retry sạch
        log.warn("Optimistic lock conflict: method={}, uri={}, traceId={}, cause={}",
                request.getMethod(), request.getRequestURI(), currentTraceId(), ex.getClass().getSimpleName());
        return ResponseEntity.status(ErrorCode.CONCURRENT_MODIFICATION.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.CONCURRENT_MODIFICATION));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpectedException(
            Exception ex,
            HttpServletRequest request) {
        log.error("Unexpected server error: method={}, uri={}, traceId={}",
                request.getMethod(), request.getRequestURI(), currentTraceId(), ex);
        // Không trả ex.getMessage() ra ngoài để tránh rò rỉ câu SQL hoặc thông tin hạ tầng nội bộ
        return ResponseEntity.status(ErrorCode.INTERNAL_SERVER_ERROR.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.INTERNAL_SERVER_ERROR));
    }

    private static String currentTraceId() {
        return MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY);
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

    private static String normalizeMessage(String message) {
        return (message == null || message.isBlank()) ? "Invalid value" : message.strip();
    }

    private static String extractFieldName(ConstraintViolation<?> violation) {
        if (violation.getPropertyPath() == null) {
            return "parameter";
        }
        String path = violation.getPropertyPath().toString();
        int lastDot = path.lastIndexOf('.');
        String leaf = lastDot >= 0 ? path.substring(lastDot + 1) : path;
        return leaf.isBlank() ? "parameter" : leaf;
    }
}
