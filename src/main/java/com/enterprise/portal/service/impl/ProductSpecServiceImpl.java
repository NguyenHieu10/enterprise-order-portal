package com.enterprise.portal.service.impl;

import com.enterprise.portal.dto.request.UpsertProductSpecRequest;
import com.enterprise.portal.dto.response.ProductSpecResponse;
import com.enterprise.portal.entity.mongo.ProductSpecDocument;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mongo.ProductSpecRepository;
import com.enterprise.portal.repository.mysql.ProductRepository;
import com.enterprise.portal.service.ProductSpecService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

/**
 * Service managing dynamic category-specific product specifications in MongoDB while preserving
 * referential integrity against MySQL {@code products}.
 */
@Service
@RequiredArgsConstructor
public class ProductSpecServiceImpl implements ProductSpecService {

    private static final int MAX_ATTRIBUTE_KEY_LENGTH = 64;
    private static final int MAX_ATTRIBUTE_NESTING_DEPTH = 5;
    private static final int MAX_COLLECTION_SIZE = 50;
    private static final int MAX_TAG_LENGTH = 50;

    private final ProductRepository productRepository;
    private final ProductSpecRepository productSpecRepository;
    private final MongoTemplate mongoTemplate;

    @Override
    public ProductSpecResponse getByProductId(Long productId) {
        validatePositiveProductId(productId);
        ProductSpecDocument document = productSpecRepository.findByProductId(productId)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.RESOURCE_NOT_FOUND,
                        "Product specifications not found for product: " + productId));
        return toResponse(document);
    }

    @Override
    public ProductSpecResponse upsert(Long productId, UpsertProductSpecRequest request) {
        validatePositiveProductId(productId);
        if (request == null || request.attributes() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "attributes must not be null");
        }

        Map<String, Object> sanitizedAttributes = sanitizeAttributeMap(request.attributes(), 1);
        List<String> normalizedTags = normalizeTags(request.tags());

        // Bảo toàn toàn vẹn tham chiếu giữa MySQL và MongoDB, đồng thời đồng bộ sku và category chuẩn
        Product product = productRepository.findById(productId)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.PRODUCT_NOT_FOUND,
                        "Product not found: " + productId));

        Query query = Query.query(Criteria.where("productId").is(productId));
        Update update = new Update()
                .setOnInsert("productId", productId)
                .set("sku", product.getSku())
                .set("category", product.getCategory())
                .set("attributes", sanitizedAttributes)
                .set("tags", normalizedTags)
                .set("updatedAt", Instant.now());

        // Dùng Atomic Upsert để hai request PUT đồng thời lần đầu không đụng DuplicateKeyException
        FindAndModifyOptions options = FindAndModifyOptions.options().upsert(true).returnNew(true);
        ProductSpecDocument saved = mongoTemplate.findAndModify(query, update, options, ProductSpecDocument.class);
        if (saved == null) {
            throw new IllegalStateException("Atomic product spec upsert returned null for productId=" + productId);
        }
        return toResponse(saved);
    }

    @Override
    public List<ProductSpecResponse> findByCategoryAndTag(String category, String tag) {
        if (category == null || category.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "category must not be blank");
        }
        String normalizedCategory = category.strip();
        List<ProductSpecDocument> documents = (tag != null && !tag.isBlank())
                ? productSpecRepository.findByCategoryAndTagsContainingOrderByUpdatedAtDesc(
                        normalizedCategory,
                        tag.strip())
                : productSpecRepository.findByCategoryOrderByUpdatedAtDesc(normalizedCategory);

        return documents.stream()
                .map(ProductSpecServiceImpl::toResponse)
                .toList();
    }

    @Override
    public void deleteByProductId(Long productId) {
        validatePositiveProductId(productId);
        long deletedCount = productSpecRepository.deleteByProductId(productId);
        if (deletedCount == 0L) {
            throw new BusinessException(
                    ErrorCode.RESOURCE_NOT_FOUND,
                    "Product specifications not found for product: " + productId);
        }
    }

    private static void validatePositiveProductId(Long productId) {
        if (productId == null || productId <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Product ID must be positive");
        }
    }

    private static Map<String, Object> sanitizeAttributeMap(Map<?, ?> rawMap, int depth) {
        // giới hạn độ sâu lồng nhau và số phần tử để chống payload DoS và trần BSON 16MB của MongoDB
        if (depth > MAX_ATTRIBUTE_NESTING_DEPTH) {
            throw new BusinessException(
                    ErrorCode.VALIDATION_ERROR,
                    "Attribute nesting depth must not exceed " + MAX_ATTRIBUTE_NESTING_DEPTH);
        }
        if (rawMap.size() > MAX_COLLECTION_SIZE) {
            throw new BusinessException(
                    ErrorCode.VALIDATION_ERROR,
                    "Attribute map must contain at most " + MAX_COLLECTION_SIZE + " entries");
        }
        Map<String, Object> sanitized = new LinkedHashMap<>(rawMap.size());
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            if (!(entry.getKey() instanceof String rawKey)) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "Attribute key must be a non-blank string");
            }
            String key = rawKey.strip();
            // Chặn key bắt đầu bằng "$" hoặc chứa "." (kể cả key lồng nhau) chống MongoDB Operator/Dot Injection
            if (key.isEmpty() || key.length() > MAX_ATTRIBUTE_KEY_LENGTH || key.startsWith("$") || key.contains(".")) {
                throw new BusinessException(
                        ErrorCode.VALIDATION_ERROR,
                        "Invalid attribute key: must be 1-64 chars, must not start with '$' or contain '.'");
            }
            // Chặn hai key trùng nhau sau khi strip() (vd "cpu" và " cpu ") thay vì âm thầm ghi đè
            if (sanitized.containsKey(key)) {
                throw new BusinessException(
                        ErrorCode.VALIDATION_ERROR,
                        "Duplicate attribute key after normalization: " + key);
            }
            sanitized.put(key, sanitizeAttributeValue(entry.getValue(), depth));
        }
        return sanitized;
    }

    private static Object sanitizeAttributeValue(Object value, int depth) {
        if (value instanceof Map<?, ?> nestedMap) {
            return sanitizeAttributeMap(nestedMap, depth + 1);
        }
        if (value instanceof List<?> nestedList) {
            int nextDepth = depth + 1;
            if (nextDepth > MAX_ATTRIBUTE_NESTING_DEPTH) {
                throw new BusinessException(
                        ErrorCode.VALIDATION_ERROR,
                        "Attribute nesting depth must not exceed " + MAX_ATTRIBUTE_NESTING_DEPTH);
            }
            if (nestedList.size() > MAX_COLLECTION_SIZE) {
                throw new BusinessException(
                        ErrorCode.VALIDATION_ERROR,
                        "Attribute list must contain at most " + MAX_COLLECTION_SIZE + " elements");
            }
            List<Object> sanitizedList = new ArrayList<>(nestedList.size());
            for (Object item : nestedList) {
                sanitizedList.add(sanitizeAttributeValue(item, nextDepth));
            }
            return sanitizedList;
        }
        return value;
    }

    private static List<String> normalizeTags(List<String> rawTags) {
        if (rawTags == null || rawTags.isEmpty()) {
            return List.of();
        }
        Set<String> deduplicated = new LinkedHashSet<>();
        for (String rawTag : rawTags) {
            if (rawTag == null) {
                continue;
            }
            String normalized = rawTag.strip();
            if (normalized.isEmpty()) {
                continue;
            }
            if (normalized.length() > MAX_TAG_LENGTH) {
                throw new BusinessException(
                        ErrorCode.VALIDATION_ERROR,
                        "Tag length must not exceed " + MAX_TAG_LENGTH + " characters");
            }
            deduplicated.add(normalized);
        }
        return List.copyOf(deduplicated);
    }

    private static ProductSpecResponse toResponse(ProductSpecDocument document) {
        return new ProductSpecResponse(
                document.getId(),
                document.getProductId(),
                document.getSku(),
                document.getCategory(),
                document.getAttributes(),
                document.getTags(),
                document.getUpdatedAt());
    }
}
