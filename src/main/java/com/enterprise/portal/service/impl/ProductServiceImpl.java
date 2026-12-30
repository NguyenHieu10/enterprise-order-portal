package com.enterprise.portal.service.impl;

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
import com.enterprise.portal.service.ProductService;
import jakarta.persistence.criteria.Predicate;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Default {@link ProductService} implementation backed by MySQL via Spring Data JPA.
 */
@Service
@RequiredArgsConstructor
public class ProductServiceImpl implements ProductService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final Set<String> ALLOWED_SORT_FIELDS = Set.of("id", "price", "name", "createdAt", "stock");

    private final ProductRepository productRepository;
    private final ProductMapper productMapper;
    private final ProductCacheService productCacheService;
    private final ApplicationEventPublisher eventPublisher;

    @Override
    @Transactional(readOnly = true)
    public PageResponse<ProductResponse> search(ProductSearchRequest request) {
        ProductSearchRequest safeRequest = request != null
            ? request
            : new ProductSearchRequest(null, null, null, null, null, null, null, null, null);

        if (safeRequest.minPrice() != null
                && safeRequest.maxPrice() != null
                && safeRequest.minPrice().compareTo(safeRequest.maxPrice()) > 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "minPrice must be less than or equal to maxPrice");
        }

        Pageable pageable = buildPageable(safeRequest);
        Specification<Product> specification = buildSpecification(safeRequest);
        Page<ProductResponse> resultPage = productRepository.findAll(specification, pageable)
                .map(productMapper::toResponse);
        return PageResponse.from(resultPage);
    }

    @Override
    public ProductResponse getById(Long id) {
        // Không gắn @Transactional ở đây để Redis cache hit hoàn tất với 0 kết nối HikariCP
        requireValidId(id);
        return productCacheService.getOrLoad(
                        id,
                        () -> productRepository.findById(id).map(productMapper::toResponse))
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.PRODUCT_NOT_FOUND,
                        "Product not found with id: " + id));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ProductResponse create(CreateProductRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }
        String normalizedSku = request.sku().strip();
        if (productRepository.existsBySku(normalizedSku)) {
            throw new BusinessException(ErrorCode.DUPLICATE_SKU, "Product SKU already exists: " + normalizedSku);
        }

        Product product = productMapper.toEntity(request);
        try {
            // Dùng saveAndFlush để ép INSERT chạy ngay trong try/catch, bắt kịp Race Condition trùng UNIQUE SKU
            Product saved = productRepository.saveAndFlush(product);
            // Xóa mọi null-marker cũ (nếu có) sau khi commit để request tiếp theo đọc ngay sản phẩm mới
            eventPublisher.publishEvent(ProductCacheInvalidationEvent.of(saved.getId()));
            return productMapper.toResponse(saved);
        } catch (DataIntegrityViolationException ex) {
            throw new BusinessException(ErrorCode.DUPLICATE_SKU, "Product SKU already exists: " + normalizedSku, ex);
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ProductResponse update(Long id, UpdateProductRequest request, boolean adminActor) {
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }
        Product product = findProductOrThrow(id);
        boolean changesDiscontinued = product.getStatus() != request.status()
                && (product.getStatus() == ProductStatus.DISCONTINUED
                        || request.status() == ProductStatus.DISCONTINUED);
        // Chặn STAFF lách luật DELETE /{id} bằng cách tự đổi trạng thái vào hoặc ra khỏi DISCONTINUED
        if (changesDiscontinued && !adminActor) {
            throw new BusinessException(
                    ErrorCode.FORBIDDEN,
                    "Only administrators can transition products into or out of DISCONTINUED");
        }
        if (request.status() == ProductStatus.ACTIVE && product.getStock() == 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Cannot set status to ACTIVE when stock is zero");
        }
        // Chặn trường hợp form edit mở trước lúc nhập kho vô tình ép sản phẩm còn hàng về OUT_OF_STOCK không đặt mua được
        if (request.status() == ProductStatus.OUT_OF_STOCK && product.getStock() > 0) {
            throw new BusinessException(
                    ErrorCode.VALIDATION_ERROR,
                    "Cannot set status to OUT_OF_STOCK when stock is greater than zero");
        }
        productMapper.applyUpdate(product, request);
        Product saved = productRepository.save(product);
        eventPublisher.publishEvent(ProductCacheInvalidationEvent.of(saved.getId()));
        return productMapper.toResponse(saved);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ProductResponse adjustStock(Long id, AdjustStockRequest request) {
        requireValidId(id);
        if (request == null || request.delta() == null) {
            throw new IllegalArgumentException("Stock adjustment request and delta must not be null");
        }
        int delta = request.delta();
        if (delta == 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Stock delta must not be zero");
        }

        int updatedRows = productRepository.adjustStockAtomically(
                id,
                delta,
                ProductStatus.ACTIVE,
                ProductStatus.OUT_OF_STOCK,
                ProductStatus.DISCONTINUED,
                LocalDateTime.now());
        if (updatedRows == 0) {
            // Phân biệt 404 (không có sản phẩm) với 409 (tồn tại nhưng không đủ tồn kho để trừ)
            if (!productRepository.existsById(id)) {
                throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND, "Product not found with id: " + id);
            }
            throw new BusinessException(ErrorCode.INSUFFICIENT_STOCK, "Insufficient stock for product id: " + id);
        }

        eventPublisher.publishEvent(ProductCacheInvalidationEvent.of(id));
        return productMapper.toResponse(findProductOrThrow(id));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ProductResponse discontinue(Long id) {
        // Soft-delete sang DISCONTINUED để bảo toàn lịch sử order_items thay vì xóa cứng khỏi MySQL
        Product product = findProductOrThrow(id);
        product.setStatus(ProductStatus.DISCONTINUED);
        Product saved = productRepository.save(product);
        eventPublisher.publishEvent(ProductCacheInvalidationEvent.of(saved.getId()));
        return productMapper.toResponse(saved);
    }

    private Product findProductOrThrow(Long id) {
        requireValidId(id);
        return productRepository.findById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.PRODUCT_NOT_FOUND, "Product not found with id: " + id));
    }

    private static void requireValidId(Long id) {
        if (id == null || id <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Product id must be positive");
        }
    }

    private static Pageable buildPageable(ProductSearchRequest request) {
        int page = Math.max(0, request.resolvedPage());
        int size = Math.min(MAX_PAGE_SIZE, Math.max(1, request.resolvedSize()));

        String sortBy = (request.sortBy() == null || request.sortBy().isBlank())
                ? ProductSearchRequest.DEFAULT_SORT_BY
                : request.sortBy().strip();
        if (!ALLOWED_SORT_FIELDS.contains(sortBy)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Unsupported sort field: " + sortBy);
        }

        Sort.Direction direction = resolveSortDirection(request.sortDir());
        // Nối thêm cột khóa chính id làm tie-breaker để tránh lặp/sót sản phẩm giữa các trang khi trùng giá trị sort
        Sort sort = "id".equals(sortBy)
                ? Sort.by(direction, "id")
                : Sort.by(direction, sortBy).and(Sort.by(direction, "id"));
        return PageRequest.of(page, size, sort);
    }

    private static Sort.Direction resolveSortDirection(String rawDir) {
        if (rawDir == null || rawDir.isBlank()) {
            return Sort.Direction.DESC;
        }
        String normalized = rawDir.strip().toLowerCase(Locale.ROOT);
        if ("asc".equals(normalized)) {
            return Sort.Direction.ASC;
        }
        if ("desc".equals(normalized)) {
            return Sort.Direction.DESC;
        }
        throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Invalid sortDir: must be 'asc' or 'desc'");
    }

    private static Specification<Product> buildSpecification(ProductSearchRequest request) {
        // Chỉ gắn predicate cho filter có giá trị để MySQL tận dụng Leftmost Prefix của idx_products_category_status_price
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (request.category() != null && !request.category().isBlank()) {
                predicates.add(cb.equal(root.get("category"), request.category().strip().toUpperCase(Locale.ROOT)));
            }
            if (request.status() != null) {
                predicates.add(cb.equal(root.get("status"), request.status()));
            }
            BigDecimal minPrice = request.minPrice();
            if (minPrice != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("price"), minPrice));
            }
            BigDecimal maxPrice = request.maxPrice();
            if (maxPrice != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("price"), maxPrice));
            }
            if (request.keyword() != null && !request.keyword().isBlank()) {
                String escaped = escapeLikePattern(request.keyword().strip().toLowerCase(Locale.ROOT));
                String pattern = "%" + escaped + "%";
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("name")), pattern, '\\'),
                        cb.like(cb.lower(root.get("sku")), pattern, '\\')));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };
    }

    private static String escapeLikePattern(String keyword) {
        // Escape ký tự đặc biệt của SQL LIKE để input như "100%" không biến thành khớp toàn bảng
        return keyword.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }
}
