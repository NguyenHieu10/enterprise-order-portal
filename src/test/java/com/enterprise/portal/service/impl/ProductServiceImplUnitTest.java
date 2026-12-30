package com.enterprise.portal.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.enterprise.portal.dto.request.AdjustStockRequest;
import com.enterprise.portal.dto.request.CreateProductRequest;
import com.enterprise.portal.dto.request.ProductSearchRequest;
import com.enterprise.portal.dto.request.UpdateProductRequest;
import com.enterprise.portal.dto.response.PageResponse;
import com.enterprise.portal.dto.response.ProductResponse;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.event.ProductCacheInvalidationEvent;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.service.ProductCacheService;
import com.enterprise.portal.service.ProductMapper;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;

/**
 * Pure JUnit 5 + Mockito unit tests covering Normal, Boundary, and Abnormal PCL cases
 * of {@link ProductServiceImpl} with zero Spring Context or external database dependency.
 */
@ExtendWith(MockitoExtension.class)
class ProductServiceImplUnitTest {

    @Mock
    private ProductRepository productRepository;

    @Mock
    private ProductMapper productMapper;

    @Mock
    private ProductCacheService productCacheService;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private ProductServiceImpl productService;

    @BeforeEach
    void setUp() {
        productService = new ProductServiceImpl(
                productRepository,
                productMapper,
                productCacheService,
                eventPublisher);
    }

    @Test
    @DisplayName("PCL-PRD-01: Validates search bounds, clamps page/size, and appends id tie-breaker to sort")
    void search_shouldValidateBoundsClampPageSizeAndAppendIdTieBreaker() {
        ProductSearchRequest invertedPrices = new ProductSearchRequest(
                null, null, new BigDecimal("500.00"), new BigDecimal("100.00"), null, 0, 20, "price", "asc");
        assertBusinessError(() -> productService.search(invertedPrices), ErrorCode.VALIDATION_ERROR);

        ProductSearchRequest badSortField = new ProductSearchRequest(
                null, null, null, null, null, 0, 20, "secretColumn", "asc");
        assertBusinessError(() -> productService.search(badSortField), ErrorCode.VALIDATION_ERROR);

        ProductSearchRequest badSortDir = new ProductSearchRequest(
                null, null, null, null, null, 0, 20, "price", "sideways");
        assertBusinessError(() -> productService.search(badSortDir), ErrorCode.VALIDATION_ERROR);

        when(productRepository.findAll(ArgumentMatchers.<Specification<Product>>any(), any(Pageable.class)))
                .thenAnswer(inv -> new PageImpl<>(List.of(), inv.getArgument(1), 0));

        // Kiểm chứng clamp biên: page = -5 -> 0, size = 500 -> 100, nối thêm tie-breaker id: ASC
        ProductSearchRequest oversizedPage = new ProductSearchRequest(
                "laptop", ProductStatus.ACTIVE, null, null, "thinkpad", -5, 500, "price", "asc");
        PageResponse<ProductResponse> clamped = productService.search(oversizedPage);
        assertThat(clamped.page()).isZero();
        assertThat(clamped.size()).isEqualTo(100);

        // Trường hợp request == null fallback mặc định page=0, size=20, sort=[createdAt: DESC, id: DESC]
        PageResponse<ProductResponse> defaults = productService.search(null);
        assertThat(defaults.page()).isZero();
        assertThat(defaults.size()).isEqualTo(20);

        // Trường hợp sortBy = "id" không được nối lặp [id, id]
        productService.search(new ProductSearchRequest(null, null, null, null, null, 0, 10, "id", "desc"));

        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        verify(productRepository, times(3))
                .findAll(ArgumentMatchers.<Specification<Product>>any(), pageableCaptor.capture());

        List<Pageable> capturedPageables = pageableCaptor.getAllValues();
        assertThat(capturedPageables.get(0).getPageNumber()).isZero();
        assertThat(capturedPageables.get(0).getPageSize()).isEqualTo(100);
        assertThat(capturedPageables.get(0).getSort().stream().toList()).containsExactly(
                Sort.Order.asc("price"),
                Sort.Order.asc("id"));

        assertThat(capturedPageables.get(1).getPageNumber()).isZero();
        assertThat(capturedPageables.get(1).getPageSize()).isEqualTo(20);
        assertThat(capturedPageables.get(1).getSort().stream().toList()).containsExactly(
                Sort.Order.desc("createdAt"),
                Sort.Order.desc("id"));

        assertThat(capturedPageables.get(2).getSort().stream().toList()).containsExactly(
                Sort.Order.desc("id"));
    }

    @Test
    @DisplayName("PCL-PRD-02: Validates product ID, serves cache hits without DB query, and throws 404 on miss")
    void getById_shouldValidateIdReturnCacheHitAndThrowNotFoundOnEmpty() {
        assertBusinessError(() -> productService.getById(null), ErrorCode.VALIDATION_ERROR);
        assertBusinessError(() -> productService.getById(0L), ErrorCode.VALIDATION_ERROR);
        assertBusinessError(() -> productService.getById(-3L), ErrorCode.VALIDATION_ERROR);
        verifyNoInteractions(productCacheService, productRepository);

        ProductResponse cached = sampleProductResponse(10L, "SKU-10", 5, ProductStatus.ACTIVE);
        when(productCacheService.getOrLoad(eq(10L), any())).thenReturn(Optional.of(cached));
        assertThat(productService.getById(10L)).isSameAs(cached);
        verifyNoInteractions(productRepository);

        // Cache miss thực thi trực tiếp callback dbLoader để kiểm chứng dây nối tới productRepository + productMapper
        Product dbProduct = product(20L, "SKU-20", 7, ProductStatus.ACTIVE);
        ProductResponse mappedFromDb = sampleProductResponse(20L, "SKU-20", 7, ProductStatus.ACTIVE);
        when(productRepository.findById(20L)).thenReturn(Optional.of(dbProduct));
        when(productMapper.toResponse(dbProduct)).thenReturn(mappedFromDb);
        when(productCacheService.getOrLoad(eq(20L), any())).thenAnswer(invocation -> {
            Supplier<?> dbLoader = invocation.getArgument(1);
            return dbLoader.get();
        });
        assertThat(productService.getById(20L)).isSameAs(mappedFromDb);
        verify(productRepository).findById(20L);
        verify(productMapper).toResponse(dbProduct);

        when(productCacheService.getOrLoad(eq(404L), any())).thenReturn(Optional.empty());
        assertBusinessError(() -> productService.getById(404L), ErrorCode.PRODUCT_NOT_FOUND);
    }

    @Test
    @DisplayName("PCL-PRD-03: Rejects null create request and translates duplicate SKU pre-check and race condition")
    void create_shouldRejectNullAndTranslateDuplicateSkuPreCheckAndConstraintViolation() {
        assertThatThrownBy(() -> productService.create(null))
                .isInstanceOf(IllegalArgumentException.class);

        CreateProductRequest req = new CreateProductRequest(
                "  SKU-DUP-01  ", "Laptop", "LAPTOP", new BigDecimal("1000.00"), 5);
        when(productRepository.existsBySku("SKU-DUP-01")).thenReturn(true);
        assertBusinessError(() -> productService.create(req), ErrorCode.DUPLICATE_SKU);
        verify(productRepository, never()).saveAndFlush(any(Product.class));

        // Race condition: pre-check trả false nhưng saveAndFlush đụng UNIQUE constraint trên MySQL
        when(productRepository.existsBySku("SKU-DUP-01")).thenReturn(false);
        Product transientEntity = product(null, "SKU-DUP-01", 5, ProductStatus.ACTIVE);
        when(productMapper.toEntity(req)).thenReturn(transientEntity);
        DataIntegrityViolationException dbConflict = new DataIntegrityViolationException("Duplicate entry");
        when(productRepository.saveAndFlush(transientEntity)).thenThrow(dbConflict);

        assertThatThrownBy(() -> productService.create(req))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException bizEx = (BusinessException) ex;
                    assertThat(bizEx.getErrorCode()).isEqualTo(ErrorCode.DUPLICATE_SKU);
                    assertThat(bizEx.getCause()).isSameAs(dbConflict);
                });
        verifyNoInteractions(eventPublisher);
    }

    @Test
    @DisplayName("PCL-PRD-04: Creates product via saveAndFlush and publishes cache invalidation event")
    void create_shouldSaveAndFlushAndPublishCacheInvalidationEvent() {
        CreateProductRequest req = new CreateProductRequest(
                "SKU-NEW-01", "ThinkPad", "LAPTOP", new BigDecimal("2000.00"), 8);
        Product toSave = product(null, "SKU-NEW-01", 8, ProductStatus.ACTIVE);
        Product saved = product(42L, "SKU-NEW-01", 8, ProductStatus.ACTIVE);
        ProductResponse expected = sampleProductResponse(42L, "SKU-NEW-01", 8, ProductStatus.ACTIVE);

        when(productRepository.existsBySku("SKU-NEW-01")).thenReturn(false);
        when(productMapper.toEntity(req)).thenReturn(toSave);
        when(productRepository.saveAndFlush(toSave)).thenReturn(saved);
        when(productMapper.toResponse(saved)).thenReturn(expected);

        ProductResponse result = productService.create(req);
        assertThat(result).isSameAs(expected);

        ArgumentCaptor<ProductCacheInvalidationEvent> eventCaptor =
                ArgumentCaptor.forClass(ProductCacheInvalidationEvent.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        assertThat(eventCaptor.getValue().productIds()).containsExactly(42L);
    }

    @Test
    @DisplayName("PCL-PRD-05: Rejects setting ACTIVE when stock is zero and updates valid products with cache invalidation")
    void update_shouldRejectActiveWithZeroStockAndPublishInvalidationOnValidUpdate() {
        assertThatThrownBy(() -> productService.update(1L, null))
                .isInstanceOf(IllegalArgumentException.class);

        UpdateProductRequest activeReq = new UpdateProductRequest(
                "Updated Name", "LAPTOP", new BigDecimal("1500.00"), ProductStatus.ACTIVE);

        when(productRepository.findById(404L)).thenReturn(Optional.empty());
        assertBusinessError(() -> productService.update(404L, activeReq), ErrorCode.PRODUCT_NOT_FOUND);

        Product zeroStockProduct = product(11L, "SKU-11", 0, ProductStatus.OUT_OF_STOCK);
        when(productRepository.findById(11L)).thenReturn(Optional.of(zeroStockProduct));
        assertBusinessError(() -> productService.update(11L, activeReq), ErrorCode.VALIDATION_ERROR);
        verify(productRepository, never()).save(any(Product.class));

        // Chặn cả chiều ngược lại: sản phẩm còn hàng (stock > 0) không được chuyển về OUT_OF_STOCK
        Product stockedForOutOfStockCheck = product(13L, "SKU-13", 3, ProductStatus.ACTIVE);
        UpdateProductRequest outOfStockReq = new UpdateProductRequest(
                "Updated Name", "LAPTOP", new BigDecimal("1500.00"), ProductStatus.OUT_OF_STOCK);
        when(productRepository.findById(13L)).thenReturn(Optional.of(stockedForOutOfStockCheck));
        assertBusinessError(() -> productService.update(13L, outOfStockReq), ErrorCode.VALIDATION_ERROR);
        verify(productRepository, never()).save(any(Product.class));

        Product stockedProduct = product(12L, "SKU-12", 4, ProductStatus.ACTIVE);
        ProductResponse expected = sampleProductResponse(12L, "SKU-12", 4, ProductStatus.ACTIVE);
        when(productRepository.findById(12L)).thenReturn(Optional.of(stockedProduct));
        when(productRepository.save(stockedProduct)).thenReturn(stockedProduct);
        when(productMapper.toResponse(stockedProduct)).thenReturn(expected);

        ProductResponse result = productService.update(12L, activeReq);
        assertThat(result).isSameAs(expected);
        verify(productMapper).applyUpdate(stockedProduct, activeReq);
        verify(productRepository).save(stockedProduct);

        ArgumentCaptor<ProductCacheInvalidationEvent> eventCaptor =
                ArgumentCaptor.forClass(ProductCacheInvalidationEvent.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        assertThat(eventCaptor.getValue().productIds()).containsExactly(12L);
    }

    @Test
    @DisplayName("update rejects STAFF transitioning into or out of DISCONTINUED and allows ADMIN")
    void update_shouldEnforceAdminRoleForDiscontinuedTransitions() {
        Product activeProduct = product(21L, "SKU-21", 5, ProductStatus.ACTIVE);
        UpdateProductRequest discontinueReq = new UpdateProductRequest(
                "Laptop", "LAPTOP", new BigDecimal("1500.00"), ProductStatus.DISCONTINUED);
        when(productRepository.findById(21L)).thenReturn(Optional.of(activeProduct));

        // STAFF (adminActor = false) không được chuyển ACTIVE -> DISCONTINUED
        assertBusinessError(() -> productService.update(21L, discontinueReq, false), ErrorCode.FORBIDDEN);
        verify(productRepository, never()).save(any(Product.class));

        // STAFF cũng không được mở lại sản phẩm đang DISCONTINUED -> ACTIVE
        Product discontinuedProduct = product(22L, "SKU-22", 5, ProductStatus.DISCONTINUED);
        UpdateProductRequest reactivateReq = new UpdateProductRequest(
                "Laptop", "LAPTOP", new BigDecimal("1500.00"), ProductStatus.ACTIVE);
        when(productRepository.findById(22L)).thenReturn(Optional.of(discontinuedProduct));
        assertBusinessError(() -> productService.update(22L, reactivateReq, false), ErrorCode.FORBIDDEN);
        verify(productRepository, never()).save(any(Product.class));

        // ADMIN (adminActor = true) được phép chuyển sang DISCONTINUED và mở lại ACTIVE
        ProductResponse discontinuedResp = sampleProductResponse(21L, "SKU-21", 5, ProductStatus.DISCONTINUED);
        when(productRepository.save(activeProduct)).thenReturn(activeProduct);
        when(productMapper.toResponse(activeProduct)).thenReturn(discontinuedResp);
        assertThat(productService.update(21L, discontinueReq, true)).isSameAs(discontinuedResp);
    }

    @Test
    @DisplayName("PCL-PRD-06: Validates stock delta, distinguishes 404 vs 409 on zero updated rows, and invalidates cache")
    void adjustStock_shouldValidateDeltaDistinguishNotFoundVsInsufficientAndInvalidateCache() {
        assertThatThrownBy(() -> productService.adjustStock(1L, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> productService.adjustStock(1L, new AdjustStockRequest(null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertBusinessError(() -> productService.adjustStock(1L, new AdjustStockRequest(0)), ErrorCode.VALIDATION_ERROR);

        // updatedRows == 0 và không tồn tại -> 404 PRODUCT_NOT_FOUND
        when(productRepository.adjustStockAtomically(
                eq(99L), eq(-5), eq(ProductStatus.ACTIVE), eq(ProductStatus.OUT_OF_STOCK),
                eq(ProductStatus.DISCONTINUED), any(LocalDateTime.class)))
                .thenReturn(0);
        when(productRepository.existsById(99L)).thenReturn(false);
        assertBusinessError(
                () -> productService.adjustStock(99L, new AdjustStockRequest(-5)),
                ErrorCode.PRODUCT_NOT_FOUND);

        // updatedRows == 0 nhưng tồn tại -> 409 INSUFFICIENT_STOCK
        when(productRepository.existsById(99L)).thenReturn(true);
        assertBusinessError(
                () -> productService.adjustStock(99L, new AdjustStockRequest(-5)),
                ErrorCode.INSUFFICIENT_STOCK);
        verifyNoInteractions(eventPublisher);

        // Thành công: phát ProductCacheInvalidationEvent và đọc lại trạng thái mới nhất
        Product updated = product(15L, "SKU-15", 15, ProductStatus.ACTIVE);
        ProductResponse expected = sampleProductResponse(15L, "SKU-15", 15, ProductStatus.ACTIVE);
        when(productRepository.adjustStockAtomically(
                eq(15L), eq(5), eq(ProductStatus.ACTIVE), eq(ProductStatus.OUT_OF_STOCK),
                eq(ProductStatus.DISCONTINUED), any(LocalDateTime.class)))
                .thenReturn(1);
        when(productRepository.findById(15L)).thenReturn(Optional.of(updated));
        when(productMapper.toResponse(updated)).thenReturn(expected);

        ProductResponse result = productService.adjustStock(15L, new AdjustStockRequest(5));
        assertThat(result).isSameAs(expected);
        ArgumentCaptor<ProductCacheInvalidationEvent> eventCaptor =
                ArgumentCaptor.forClass(ProductCacheInvalidationEvent.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        assertThat(eventCaptor.getValue().productIds()).containsExactly(15L);
    }

    @Test
    @DisplayName("PCL-PRD-07: Soft-deletes product to DISCONTINUED, publishes cache invalidation, and handles 404")
    void discontinue_shouldMarkDiscontinuedAndPublishInvalidationEvent() {
        when(productRepository.findById(404L)).thenReturn(Optional.empty());
        assertBusinessError(() -> productService.discontinue(404L), ErrorCode.PRODUCT_NOT_FOUND);

        Product existing = product(25L, "SKU-25", 10, ProductStatus.ACTIVE);
        ProductResponse expected = sampleProductResponse(25L, "SKU-25", 10, ProductStatus.DISCONTINUED);
        when(productRepository.findById(25L)).thenReturn(Optional.of(existing));
        when(productRepository.save(existing)).thenReturn(existing);
        when(productMapper.toResponse(existing)).thenReturn(expected);

        ProductResponse result = productService.discontinue(25L);
        assertThat(result).isSameAs(expected);
        assertThat(existing.getStatus()).isEqualTo(ProductStatus.DISCONTINUED);
        verify(productRepository).save(existing);

        ArgumentCaptor<ProductCacheInvalidationEvent> eventCaptor =
                ArgumentCaptor.forClass(ProductCacheInvalidationEvent.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        assertThat(eventCaptor.getValue().productIds()).containsExactly(25L);
    }

    private static void assertBusinessError(Runnable action, ErrorCode expectedCode) {
        assertThatThrownBy(action::run)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode()).isEqualTo(expectedCode));
    }

    private static Product product(Long id, String sku, int stock, ProductStatus status) {
        return Product.builder()
                .id(id)
                .sku(sku)
                .name("Product " + sku)
                .category("LAPTOP")
                .price(new BigDecimal("1000.00"))
                .stock(stock)
                .status(status)
                .build();
    }

    private static ProductResponse sampleProductResponse(Long id, String sku, int stock, ProductStatus status) {
        return new ProductResponse(
                id,
                sku,
                "Product " + sku,
                "LAPTOP",
                new BigDecimal("1000.00"),
                stock,
                status,
                LocalDateTime.now(),
                LocalDateTime.now());
    }
}
