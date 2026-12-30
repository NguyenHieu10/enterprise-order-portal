package com.enterprise.portal.exception;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.dto.request.validation.PriceRangeAware;
import com.enterprise.portal.dto.request.validation.ValidPriceRange;
import com.enterprise.portal.dto.request.validation.ValidSku;
import com.enterprise.portal.dto.response.ApiResponse;
import com.enterprise.portal.dto.response.FieldErrorDetail;
import com.enterprise.portal.util.TraceIdFilter;
import jakarta.persistence.OptimisticLockException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Valid;
import jakarta.validation.Validator;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Standalone MVC and validation tests verifying {@link ApiResponse}, {@link GlobalExceptionHandler},
 * custom constraints, and trace ID correlation.
 */
class GlobalExceptionHandlerTest {

    private LocalValidatorFactoryBean validator;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.validator = new LocalValidatorFactoryBean();
        this.validator.afterPropertiesSet();
        this.mockMvc = MockMvcBuilders.standaloneSetup(new TestApiController(this.validator))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new TraceIdFilter())
                .setValidator(this.validator)
                .build();
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
        if (this.validator != null) {
            this.validator.close();
        }
    }

    @Test
    void okResponseReturnsStandardEnvelopeWithTraceIdAndClearsMdc() throws Exception {
        mockMvc.perform(get("/test/ok").header(TraceIdFilter.TRACE_ID_HEADER, "trace-abc-123"))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, "trace-abc-123"))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value(ApiResponse.SUCCESS_CODE))
                .andExpect(jsonPath("$.message").value(ApiResponse.DEFAULT_SUCCESS_MESSAGE))
                .andExpect(jsonPath("$.data").value("hello"))
                .andExpect(jsonPath("$.traceId").value("trace-abc-123"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());

        assertNull(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY));
    }

    @Test
    void businessExceptionMapsToErrorCodeHttpStatusAndPayload() throws Exception {
        mockMvc.perform(get("/test/business-error"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.INSUFFICIENT_STOCK.getCode()))
                .andExpect(jsonPath("$.message").value("Product LAP-MBP-16 has only 2 units left"))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.traceId").isNotEmpty())
                .andExpect(jsonPath("$.timestamp").isNotEmpty());

        // Kiểm tra Fail-Fast khi errorCode null và fallback defaultMessage khi message blank
        assertThrows(NullPointerException.class, () -> new BusinessException(null));
        BusinessException blankMessageEx = new BusinessException(ErrorCode.PRODUCT_NOT_FOUND, "   ");
        assertEquals(ErrorCode.PRODUCT_NOT_FOUND.getDefaultMessage(), blankMessageEx.getMessage());

        // Kiểm tra nhánh 404 NoResourceFoundException
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        ResponseEntity<ApiResponse<Void>> notFoundResponse = handler.handleNoResourceFound(
                new NoResourceFoundException(HttpMethod.GET, "/test/missing", "test/missing"),
                new MockHttpServletRequest("GET", "/test/missing"));
        assertEquals(HttpStatus.NOT_FOUND, notFoundResponse.getStatusCode());
        assertNotNull(notFoundResponse.getBody());
        assertEquals(ErrorCode.RESOURCE_NOT_FOUND.getCode(), notFoundResponse.getBody().code());

        // Kiểm tra nhánh 409 OptimisticLock (xung đột @Version giữa sửa sản phẩm và đơn hàng trừ tồn kho)
        ResponseEntity<ApiResponse<Void>> conflictResponse = handler.handleOptimisticLockConflict(
                new ObjectOptimisticLockingFailureException("Product", 1L),
                new MockHttpServletRequest("PUT", "/api/v1/products/1"));
        assertEquals(HttpStatus.CONFLICT, conflictResponse.getStatusCode());
        assertNotNull(conflictResponse.getBody());
        assertEquals(ErrorCode.CONCURRENT_MODIFICATION.getCode(), conflictResponse.getBody().code());

        ResponseEntity<ApiResponse<Void>> jpaConflictResponse = handler.handleOptimisticLockConflict(
                new OptimisticLockException("Row updated by another transaction"),
                new MockHttpServletRequest("PUT", "/api/v1/products/1"));
        assertEquals(HttpStatus.CONFLICT, jpaConflictResponse.getStatusCode());

        // Kiểm tra nhánh 405 Method Not Allowed & 415 Unsupported Media Type qua MockMvc
        mockMvc.perform(delete("/test/ok"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value(ErrorCode.METHOD_NOT_ALLOWED.getCode()));

        mockMvc.perform(post("/test/products")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain text"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNSUPPORTED_MEDIA_TYPE.getCode()));
    }

    @Test
    void customAnnotationsValidateSkuAndCrossFieldPriceRange() throws Exception {
        // 1. Sai định dạng SKU và minPrice > maxPrice -> trả cả 2 lỗi theo thứ tự sort (maxPrice trước sku)
        String invalidJson = """
                {"sku":"lap--01","minPrice":500.00,"maxPrice":100.00}
                """;
        mockMvc.perform(post("/test/products")
                .contentType(MediaType.APPLICATION_JSON)
                .content(invalidJson))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.VALIDATION_ERROR.getCode()))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].field").value("maxPrice"))
                .andExpect(jsonPath("$.data[1].field").value("sku"));

        // 2. @ValidSku trả true khi null để tránh báo trùng lỗi với @NotBlank
        assertTrue(validator.validate(new SkuProbe(null)).isEmpty());
        String nullSkuJson = """
                {"sku":null,"minPrice":100.00,"maxPrice":200.00}
                """;
        mockMvc.perform(post("/test/products")
                .contentType(MediaType.APPLICATION_JSON)
                .content(nullSkuJson))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].field").value("sku"));

        // 3. SKU chuẩn và 100.00 == 100.000 theo BigDecimal.compareTo() -> hợp lệ (HTTP 200)
        String validJson = """
                {"sku":"LAP-MBP-16","minPrice":100.00,"maxPrice":100.000}
                """;
        mockMvc.perform(post("/test/products")
                .contentType(MediaType.APPLICATION_JSON)
                .content(validJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.sku").value("LAP-MBP-16"));
    }

    @Test
    void malformedJsonAndConstraintViolationReturnSafeBadRequest() throws Exception {
        // 1. JSON hỏng -> 400 INVALID_REQUEST_BODY, không lộ tên class Jackson/Java nội bộ
        MvcResult malformedResult = mockMvc.perform(post("/test/products")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{broken-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_REQUEST_BODY.getCode()))
                .andExpect(jsonPath("$.message").value(ErrorCode.INVALID_REQUEST_BODY.getDefaultMessage()))
                .andReturn();
        String malformedBody = malformedResult.getResponse().getContentAsString();
        assertFalse(malformedBody.contains("jackson"));
        assertFalse(malformedBody.contains("JsonParse"));

        // 2. ConstraintViolationException -> 400 VALIDATION_ERROR kèm field sku
        mockMvc.perform(get("/test/constraint-error").param("sku", "bad_sku"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.VALIDATION_ERROR.getCode()))
                .andExpect(jsonPath("$.data[0].field").value("sku"));

        // 3. MissingServletRequestParameterException -> 400 báo thiếu param sku
        mockMvc.perform(get("/test/constraint-error"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.VALIDATION_ERROR.getCode()))
                .andExpect(jsonPath("$.message").value("Required parameter 'sku' is missing"));

        // 4. MethodArgumentTypeMismatchException -> 400 không lộ java.lang.Long
        MvcResult mismatchResult = mockMvc.perform(get("/test/items/not-a-number"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.VALIDATION_ERROR.getCode()))
                .andExpect(jsonPath("$.message").value("Invalid value for parameter 'id'"))
                .andReturn();
        assertFalse(mismatchResult.getResponse().getContentAsString().contains("java.lang.Long"));

        // 5. Phòng thủ ConstraintViolationException có tập violations null không gây NPE (500)
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        ResponseEntity<ApiResponse<List<FieldErrorDetail>>> nullViolationsResponse = handler.handleConstraintViolation(
                new ConstraintViolationException("empty", null),
                new MockHttpServletRequest("GET", "/test/constraint-error"));
        assertEquals(HttpStatus.BAD_REQUEST, nullViolationsResponse.getStatusCode());
        assertNotNull(nullViolationsResponse.getBody());
        assertTrue(nullViolationsResponse.getBody().data().isEmpty());
    }

    @Test
    void unexpectedExceptionReturns500WithoutLeakingInternalDetails() throws Exception {
        MvcResult result = mockMvc.perform(get("/test/unexpected-error"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.INTERNAL_SERVER_ERROR.getCode()))
                .andExpect(jsonPath("$.message").value(ErrorCode.INTERNAL_SERVER_ERROR.getDefaultMessage()))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertFalse(body.contains("SQL error"));
        assertFalse(body.contains("password_hash"));
    }

    @Test
    void traceIdFilterSanitizesMaliciousHeaderAndGeneratesFallbackId() throws Exception {
        MvcResult result = mockMvc.perform(get("/test/ok").header(TraceIdFilter.TRACE_ID_HEADER, "bad\r\nid"))
                .andExpect(status().isOk())
                .andReturn();

        String generatedHeader = result.getResponse().getHeader(TraceIdFilter.TRACE_ID_HEADER);
        assertNotNull(generatedHeader);
        assertNotEquals("bad\r\nid", generatedHeader);
        assertTrue(generatedHeader.matches("^[A-Za-z0-9_-]{4,64}$"));
        assertTrue(result.getResponse().getContentAsString().contains("\"traceId\":\"" + generatedHeader + "\""));

        // Kiểm tra thêm trường hợp chứa khoảng trắng và ký tự đặc biệt
        MvcResult spaceResult = mockMvc.perform(get("/test/ok").header(TraceIdFilter.TRACE_ID_HEADER, "abc spaces!"))
                .andExpect(status().isOk())
                .andReturn();
        String fallbackHeader = spaceResult.getResponse().getHeader(TraceIdFilter.TRACE_ID_HEADER);
        assertNotNull(fallbackHeader);
        assertNotEquals("abc spaces!", fallbackHeader);
        assertTrue(fallbackHeader.matches("^[A-Za-z0-9_-]{4,64}$"));
        assertNull(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY));

        // Khi trước filter đã có sẵn traceId trong MDC, phải khôi phục lại giá trị cũ sau khi request kết thúc
        MDC.put(TraceIdFilter.TRACE_ID_MDC_KEY, "outer-trace");
        mockMvc.perform(get("/test/ok").header(TraceIdFilter.TRACE_ID_HEADER, "inner-trace-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.traceId").value("inner-trace-01"));
        assertEquals("outer-trace", MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY));
    }

    @ValidPriceRange
    record TestProductFilterRequest(
            @NotBlank(message = "SKU must not be blank") @ValidSku String sku,
            @DecimalMin(value = "0.00", message = "minPrice must be non-negative") BigDecimal minPrice,
            @DecimalMin(value = "0.00", message = "maxPrice must be non-negative") BigDecimal maxPrice)
            implements PriceRangeAware {
    }

    record SkuProbe(@ValidSku String sku) {
    }

    @RestController
    @RequestMapping("/test")
    static class TestApiController {

        private final Validator validator;

        TestApiController(Validator validator) {
            this.validator = validator;
        }

        @GetMapping("/ok")
        ApiResponse<String> ok() {
            return ApiResponse.ok("hello");
        }

        @GetMapping("/business-error")
        ApiResponse<Void> businessError() {
            throw new BusinessException(ErrorCode.INSUFFICIENT_STOCK, "Product LAP-MBP-16 has only 2 units left");
        }

        @PostMapping("/products")
        ApiResponse<TestProductFilterRequest> validateProduct(@Valid @RequestBody TestProductFilterRequest request) {
            return ApiResponse.ok(request);
        }

        @GetMapping("/constraint-error")
        ApiResponse<Void> triggerConstraintViolation(@RequestParam String sku) {
            Set<ConstraintViolation<SkuProbe>> violations = validator.validate(new SkuProbe(sku));
            if (!violations.isEmpty()) {
                throw new ConstraintViolationException(violations);
            }
            return ApiResponse.ok(null);
        }

        @GetMapping("/items/{id}")
        ApiResponse<Long> getItem(@PathVariable Long id) {
            return ApiResponse.ok(id);
        }

        @GetMapping("/unexpected-error")
        ApiResponse<Void> unexpectedError() {
            throw new IllegalStateException("SQL error: select password_hash from users failed");
        }
    }
}
