package com.enterprise.portal.service.importer;

import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import com.enterprise.portal.exception.BusinessException;
import com.enterprise.portal.exception.ErrorCode;
import com.enterprise.portal.repository.mysql.ProductBulkJdbcRepository;
import com.enterprise.portal.repository.mysql.ProductRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Validates CSV product rows and persists valid records to MySQL using JDBC batching
 * without N+1 duplicate-SKU queries.
 */
@Service
@RequiredArgsConstructor
public class ProductBulkImportService {

    private static final int SKU_LOOKUP_CHUNK_SIZE = 500;
    private static final int MAX_SKU_LENGTH = 50;
    private static final int MAX_NAME_LENGTH = 150;
    private static final int MAX_CATEGORY_LENGTH = 50;

    private final ObjectProvider<ProductImportContext> contextProvider;
    private final ProductCsvRowValidator rowValidator;
    private final ProductRepository productRepository;
    private final ProductBulkJdbcRepository productBulkJdbcRepository;

    /**
     * Parses, deduplicates, and batch-inserts valid CSV rows formatted as {@code sku,name,category,price,stock}.
     */
    @Transactional
    public ProductImportSummary importAndPersist(List<String> csvLines) {
        if (csvLines == null) {
            throw new IllegalArgumentException("csvLines must not be null");
        }

        // Lấy prototype context riêng cho từng lô import để tránh chia sẻ mutable state trên Singleton
        ProductImportContext context = contextProvider.getObject();

        Set<String> seenSkus = new HashSet<>();
        List<ParsedRow> candidates = new ArrayList<>();

        for (int i = 0; i < csvLines.size(); i++) {
            int rowNumber = i + 1;
            String line = csvLines.get(i);
            if (line == null || line.isBlank()) {
                context.recordFailure(rowNumber, "Blank row");
                continue;
            }

            // Dùng limit -1 để không làm mất cột rỗng ở cuối dòng CSV
            String[] parts = line.split(",", -1);
            if (parts.length != 5) {
                context.recordFailure(rowNumber, "Expected 5 columns");
                continue;
            }

            String sku = parts[0].strip();
            String name = parts[1].strip();
            String category = parts[2].strip();
            if (name.isBlank() || category.isBlank()) {
                context.recordFailure(rowNumber, "Name and category must not be blank");
                continue;
            }
            // Chặn sớm dữ liệu vượt giới hạn VARCHAR của MySQL để 1 dòng lỗi không làm rollback cả lô batch
            if (sku.length() > MAX_SKU_LENGTH
                    || name.length() > MAX_NAME_LENGTH
                    || category.length() > MAX_CATEGORY_LENGTH) {
                context.recordFailure(rowNumber, "Column length exceeds schema limit");
                continue;
            }

            BigDecimal price;
            int stock;
            try {
                price = new BigDecimal(parts[3].strip());
                stock = Integer.parseInt(parts[4].strip());
            } catch (NumberFormatException ex) {
                context.recordFailure(rowNumber, "Invalid numeric value");
                continue;
            }

            if (!rowValidator.isValidRow(sku, price, stock)) {
                context.recordFailure(rowNumber, "Invalid product data");
                continue;
            }

            if (!seenSkus.add(sku)) {
                context.recordFailure(rowNumber, "Duplicate SKU in batch: " + sku);
                continue;
            }

            candidates.add(new ParsedRow(rowNumber, sku, name, category, price, stock));
        }

        // Thoát sớm để không bắn câu WHERE sku IN () rỗng gây lỗi cú pháp MySQL
        if (candidates.isEmpty()) {
            return context.toSummary();
        }

        Set<String> existingSkus = findExistingSkusInChunks(candidates);
        List<Product> validProducts = new ArrayList<>();
        for (ParsedRow candidate : candidates) {
            if (existingSkus.contains(candidate.sku())) {
                context.recordFailure(candidate.rowNumber(), "SKU already exists: " + candidate.sku());
                continue;
            }

            Product product = new Product();
            product.setSku(candidate.sku());
            product.setName(candidate.name());
            product.setCategory(candidate.category().toUpperCase(Locale.ROOT));
            product.setPrice(candidate.price().setScale(2, RoundingMode.HALF_UP));
            product.setStock(candidate.stock());
            product.setStatus(candidate.stock() == 0 ? ProductStatus.OUT_OF_STOCK : ProductStatus.ACTIVE);

            validProducts.add(product);
            context.recordSuccess();
        }

        if (!validProducts.isEmpty()) {
            try {
                productBulkJdbcRepository.batchInsertProducts(
                        validProducts,
                        ProductBulkJdbcRepository.DEFAULT_BATCH_SIZE);
            } catch (DataIntegrityViolationException ex) {
                // Dịch lỗi trùng UNIQUE KEY khi nhiều lô import chạy song song sang 409 kèm giữ root cause
                throw new BusinessException(
                        ErrorCode.DUPLICATE_SKU,
                        "Bulk import failed due to duplicate product SKU",
                        ex);
            }
        }

        return context.toSummary();
    }

    private Set<String> findExistingSkusInChunks(List<ParsedRow> candidates) {
        List<String> skus = candidates.stream()
                .map(ParsedRow::sku)
                .toList();

        // Cắt chunk <= 500 SKU mỗi câu IN để an toàn packet và query plan của MySQL
        Set<String> existingSkus = new HashSet<>();
        for (int start = 0; start < skus.size(); start += SKU_LOOKUP_CHUNK_SIZE) {
            int end = Math.min(start + SKU_LOOKUP_CHUNK_SIZE, skus.size());
            existingSkus.addAll(productRepository.findExistingSkus(skus.subList(start, end)));
        }
        return existingSkus;
    }

    private record ParsedRow(
            int rowNumber,
            String sku,
            String name,
            String category,
            BigDecimal price,
            int stock) {
    }
}
