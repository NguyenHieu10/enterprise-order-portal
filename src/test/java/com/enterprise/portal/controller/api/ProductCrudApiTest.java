package com.enterprise.portal.controller.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.enterprise.portal.dto.request.AdjustStockRequest;
import com.enterprise.portal.dto.request.CreateProductRequest;
import com.enterprise.portal.dto.request.ProductSearchRequest;
import com.enterprise.portal.dto.request.UpdateProductRequest;
import com.enterprise.portal.dto.response.ApiResponse;
import com.enterprise.portal.dto.response.PageResponse;
import com.enterprise.portal.dto.response.ProductResponse;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.exception.GlobalExceptionHandler;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.service.ProductCacheService;
import com.enterprise.portal.service.ProductMapper;
import com.enterprise.portal.service.ProductService;
import com.enterprise.portal.service.impl.ProductServiceImpl;
import com.enterprise.portal.util.TraceIdFilter;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.MediaType;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

/**
 * Unit and standalone MockMvc tests for {@link ProductController}, {@link ProductServiceImpl},
 * and {@link ProductMapper}.
 */
class ProductCrudApiTest {

    private LocalValidatorFactoryBean validator;
    private ProductService productServiceMock;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.validator = new LocalValidatorFactoryBean();
        this.validator.afterPropertiesSet();
        this.productServiceMock = mock(ProductService.class);
        this.mockMvc = MockMvcBuilders.standaloneSetup(new ProductController(this.productServiceMock))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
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
    void createProductReturns201AndRejectsInvalidSkuWith400() throws Exception {
        // 1. SKU sai định dạng ("bad--sku") -> @ValidSku chặn ngay ở biên Controller với HTTP 400, không gọi Service
        String invalidJson = """
                {"sku":"bad--sku","name":"MacBook Pro","category":"LAPTOP","price":2500.00,"stock":10}
                """;
        mockMvc.perform(post("/api/v1/products")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidJson))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCode.VALIDATION_ERROR.getCode()))
                .andExpect(jsonPath("$.data[0].field").value("sku"));
        verifyNoInteractions(productServiceMock);

        // 2. Payload hợp lệ -> trả HTTP 201 Created kèm vỏ ApiResponse chuẩn và traceId
        ProductResponse created = sampleResponse(1L, "LAP-MBP-16", 10, ProductStatus.ACTIVE);
        when(productServiceMock.create(any(CreateProductRequest.class))).thenReturn(created);

        String validJson = """
                {"sku":"LAP-MBP-16","name":"MacBook Pro 16","category":"LAPTOP","price":2500.00,"stock":10}
                """;
        mockMvc.perform(post("/api/v1/products")
                        .header(TraceIdFilter.TRACE_ID_HEADER, "trace-prod-201")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validJson))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value(ApiResponse.SUCCESS_CODE))
                .andExpect(jsonPath("$.message").value("Product created successfully"))
                .andExpect(jsonPath("$.traceId").value("trace-prod-201"))
                .andExpect(jsonPath("$.data.id").value(1))
                .andExpect(jsonPath("$.data.sku").value("LAP-MBP-16"));
    }

    @Test
    void searchProductsValidatesPriceRangeAndReturnsPageResponse() throws Exception {
        // 1. minPrice > maxPrice -> @ValidPriceRange chặn HTTP 400 gắn đúng vào field "maxPrice"
        mockMvc.perform(get("/api/v1/products")
                        .param("minPrice", "500")
                        .param("maxPrice", "100"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.VALIDATION_ERROR.getCode()))
                .andExpect(jsonPath("$.data[0].field").value("maxPrice"));
        verifyNoInteractions(productServiceMock);

        // 2. Query hợp lệ -> trả HTTP 200 kèm PageResponse bất biến
        ProductResponse item = sampleResponse(1L, "LAP-MBP-16", 10, ProductStatus.ACTIVE);
        PageResponse<ProductResponse> pageResponse = new PageResponse<>(List.of(item), 0, 10, 1L, 1, false, false);
        when(productServiceMock.search(any(ProductSearchRequest.class))).thenReturn(pageResponse);

        mockMvc.perform(get("/api/v1/products")
                        .param("category", "LAPTOP")
                        .param("page", "0")
                        .param("size", "10")
                        .param("sortBy", "price")
                        .param("sortDir", "asc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].sku").value("LAP-MBP-16"))
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.hasNext").value(false));

        // 3. Kiểm tra nhanh các endpoint detail / update / stock / delete nối thông qua Controller
        when(productServiceMock.getById(1L)).thenReturn(item);
        mockMvc.perform(get("/api/v1/products/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(1));

        when(productServiceMock.update(eq(1L), any(UpdateProductRequest.class), eq(false))).thenReturn(item);
        mockMvc.perform(put("/api/v1/products/1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"MacBook Pro\",\"category\":\"LAPTOP\",\"price\":2500.00,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Product updated successfully"));

        when(productServiceMock.adjustStock(eq(1L), any(AdjustStockRequest.class))).thenReturn(item);
        mockMvc.perform(patch("/api/v1/products/1/stock")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"delta\":5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Product stock adjusted successfully"));

        ProductResponse discontinued = sampleResponse(1L, "LAP-MBP-16", 10, ProductStatus.DISCONTINUED);
        when(productServiceMock.discontinue(1L)).thenReturn(discontinued);
        mockMvc.perform(delete("/api/v1/products/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DISCONTINUED"));
    }

    @Test
    void createServiceTranslatesDuplicateSkuAndRaceConditionTo409() {
        ProductRepository repository = mock(ProductRepository.class);
        ProductServiceImpl service = newProductService(repository);
        CreateProductRequest request = new CreateProductRequest(
                "LAP-MBP-16", "MacBook Pro 16", " laptop ", new BigDecimal("1999.9"), 0);

        // 1. Trùng SKU phát hiện sớm qua existsBySku -> ném 409 DUPLICATE_SKU, không gọi INSERT
        when(repository.existsBySku("LAP-MBP-16")).thenReturn(true);
        BusinessException duplicateEx = assertThrows(BusinessException.class, () -> service.create(request));
        assertEquals(ErrorCode.DUPLICATE_SKU, duplicateEx.getErrorCode());
        verify(repository, never()).saveAndFlush(any());

        // 2. Race condition: existsBySku == false nhưng DB ném DataIntegrityViolationException -> dịch sang 409 và giữ nguyên cause
        when(repository.existsBySku("LAP-MBP-16")).thenReturn(false);
        DataIntegrityViolationException dbEx = new DataIntegrityViolationException("Duplicate entry for uk_products_sku");
        when(repository.saveAndFlush(any(Product.class))).thenThrow(dbEx);

        BusinessException raceEx = assertThrows(BusinessException.class, () -> service.create(request));
        assertEquals(ErrorCode.DUPLICATE_SKU, raceEx.getErrorCode());
        assertSame(dbEx, raceEx.getCause());

        // 3. Tạo mới với stock == 0 -> tự gán OUT_OF_STOCK, category viết hoa và price scale 2 chữ số thập phân
        when(repository.saveAndFlush(any(Product.class))).thenAnswer(invocation -> {
            Product entity = invocation.getArgument(0);
            entity.setId(99L);
            return entity;
        });

        ProductResponse response = service.create(request);
        assertEquals(99L, response.id());
        assertEquals("LAPTOP", response.category());
        assertEquals(new BigDecimal("1999.90"), response.price());
        assertEquals(0, response.stock());
        assertEquals(ProductStatus.OUT_OF_STOCK, response.status());
    }

    @Test
    void adjustStockDistinguishesNotFound404AndInsufficientStock409() {
        ProductRepository repository = mock(ProductRepository.class);
        ProductServiceImpl service = newProductService(repository);

        // 1. Validate biên: delta == 0 hoặc id <= 0 -> 400 VALIDATION_ERROR
        BusinessException zeroDeltaEx = assertThrows(
                BusinessException.class, () -> service.adjustStock(1L, new AdjustStockRequest(0)));
        assertEquals(ErrorCode.VALIDATION_ERROR, zeroDeltaEx.getErrorCode());

        BusinessException invalidIdEx = assertThrows(
                BusinessException.class, () -> service.adjustStock(0L, new AdjustStockRequest(5)));
        assertEquals(ErrorCode.VALIDATION_ERROR, invalidIdEx.getErrorCode());
        verifyNoInteractions(repository);

        // 2. Atomic UPDATE ảnh hưởng 0 dòng và sản phẩm không tồn tại -> 404 PRODUCT_NOT_FOUND
        when(repository.adjustStockAtomically(eq(404L), eq(-5), any(), any(), any(), any())).thenReturn(0);
        when(repository.existsById(404L)).thenReturn(false);

        BusinessException notFoundEx = assertThrows(
                BusinessException.class, () -> service.adjustStock(404L, new AdjustStockRequest(-5)));
        assertEquals(ErrorCode.PRODUCT_NOT_FOUND, notFoundEx.getErrorCode());

        // 3. Atomic UPDATE ảnh hưởng 0 dòng nhưng sản phẩm có tồn tại -> 409 INSUFFICIENT_STOCK
        when(repository.adjustStockAtomically(eq(10L), eq(-50), any(), any(), any(), any())).thenReturn(0);
        when(repository.existsById(10L)).thenReturn(true);

        BusinessException stockEx = assertThrows(
                BusinessException.class, () -> service.adjustStock(10L, new AdjustStockRequest(-50)));
        assertEquals(ErrorCode.INSUFFICIENT_STOCK, stockEx.getErrorCode());

        // 4. Atomic UPDATE thành công (1 dòng) -> đọc lại bản ghi mới nhất sau clearAutomatically
        Product refreshed = Product.builder()
                .id(10L)
                .sku("LAP-MBP-16")
                .name("MacBook Pro 16")
                .category("LAPTOP")
                .price(new BigDecimal("2500.00"))
                .stock(15)
                .status(ProductStatus.ACTIVE)
                .build();
        when(repository.adjustStockAtomically(eq(10L), eq(5), any(), any(), any(), any())).thenReturn(1);
        when(repository.findById(10L)).thenReturn(Optional.of(refreshed));

        ProductResponse updated = service.adjustStock(10L, new AdjustStockRequest(5));
        assertEquals(15, updated.stock());
        assertEquals(ProductStatus.ACTIVE, updated.status());
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchServiceRejectsNonWhitelistedSortByAndDiscontinueSetsStatus() {
        ProductRepository repository = mock(ProductRepository.class);
        ProductServiceImpl service = newProductService(repository);

        // 1. Chặn sortBy ngoài whitelist (tránh nổ 500 PropertyReferenceException) và sortDir không hợp lệ
        ProductSearchRequest badSortField = new ProductSearchRequest(
                null, null, null, null, null, 0, 20, "passwordHash", "desc");
        BusinessException sortFieldEx = assertThrows(BusinessException.class, () -> service.search(badSortField));
        assertEquals(ErrorCode.VALIDATION_ERROR, sortFieldEx.getErrorCode());

        ProductSearchRequest badSortDir = new ProductSearchRequest(
                null, null, null, null, null, 0, 20, "price", "sideways");
        BusinessException sortDirEx = assertThrows(BusinessException.class, () -> service.search(badSortDir));
        assertEquals(ErrorCode.VALIDATION_ERROR, sortDirEx.getErrorCode());

        // 2. Khi gọi search(null) hoặc size vượt 100 -> Service tự áp giá trị mặc định an toàn (size bị khóa trần 100)
        when(repository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));
        ProductSearchRequest oversized = new ProductSearchRequest(
                "laptop", ProductStatus.ACTIVE, null, null, "100%_test", -2, 500, "price", "asc");
        PageResponse<ProductResponse> page = service.search(oversized);
        assertEquals(0, page.totalElements());

        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        verify(repository).findAll(any(Specification.class), pageableCaptor.capture());
        Pageable captured = pageableCaptor.getValue();
        assertEquals(0, captured.getPageNumber());
        assertEquals(100, captured.getPageSize());
        assertEquals(Sort.Direction.ASC, captured.getSort().getOrderFor("price").getDirection());
        assertNotNull(captured.getSort().getOrderFor("id"));
        assertEquals(Sort.Direction.ASC, captured.getSort().getOrderFor("id").getDirection());
        assertThrows(IllegalArgumentException.class, () -> PageResponse.from(null));

        // 3. Update giữ nguyên SKU và tồn kho, chỉ cập nhật metadata
        Product existing = Product.builder()
                .id(5L)
                .sku("LAP-OLD-01")
                .name("Old Name")
                .category("OLD")
                .price(new BigDecimal("100.00"))
                .stock(25)
                .status(ProductStatus.ACTIVE)
                .build();
        when(repository.findById(5L)).thenReturn(Optional.of(existing));
        when(repository.save(any(Product.class))).thenAnswer(invocation -> invocation.getArgument(0));

        ProductResponse updated = service.update(
                5L, new UpdateProductRequest("New Name", " electronics ", new BigDecimal("120.5"), ProductStatus.ACTIVE));
        assertEquals("LAP-OLD-01", updated.sku());
        assertEquals(25, updated.stock());
        assertEquals("New Name", updated.name());
        assertEquals("ELECTRONICS", updated.category());
        assertEquals(new BigDecimal("120.50"), updated.price());

        // Chặn chuyển sang ACTIVE khi tồn kho bằng 0 để giữ nhất quán với create/adjustStock
        existing.setStock(0);
        BusinessException activeZeroStockEx = assertThrows(
                BusinessException.class,
                () -> service.update(5L, new UpdateProductRequest(
                        "New Name", "ELECTRONICS", new BigDecimal("120.50"), ProductStatus.ACTIVE)));
        assertEquals(ErrorCode.VALIDATION_ERROR, activeZeroStockEx.getErrorCode());

        // 4. Soft-delete: chuyển status = DISCONTINUED qua save(), không gọi deleteById
        ProductResponse discontinued = service.discontinue(5L);
        assertEquals(ProductStatus.DISCONTINUED, discontinued.status());
        verify(repository, never()).deleteById(any());
    }

    private static ProductServiceImpl newProductService(ProductRepository repository) {
        ProductCacheService passThroughCache = new ProductCacheService() {
            @Override
            public Optional<ProductResponse> getOrLoad(Long productId, Supplier<Optional<ProductResponse>> dbLoader) {
                return dbLoader.get();
            }

            @Override
            public void evict(Long productId) {
            }

            @Override
            public void evictAll(Collection<Long> productIds) {
            }
        };
        return new ProductServiceImpl(
                repository,
                new ProductMapper(),
                passThroughCache,
                mock(ApplicationEventPublisher.class));
    }

    private static ProductResponse sampleResponse(Long id, String sku, int stock, ProductStatus status) {
        LocalDateTime now = LocalDateTime.now();
        return new ProductResponse(
                id, sku, "MacBook Pro 16", "LAPTOP", new BigDecimal("2500.00"), stock, status, now, now);
    }
}
