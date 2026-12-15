package com.enterprise.portal.service.importer;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Singleton CSV batch import coordinator demonstrating constructor injection, Spring bean lifecycle hooks,
 * and safe prototype bean lookup via {@link ObjectProvider}.
 */
@Service
public class ProductBatchImportService {

    private static final Logger log = LoggerFactory.getLogger(ProductBatchImportService.class);

    private final ObjectProvider<ProductImportContext> contextProvider;
    private final ProductCsvRowValidator rowValidator;
    private final List<String> lifecycleEvents = new CopyOnWriteArrayList<>();

    public ProductBatchImportService(
            ObjectProvider<ProductImportContext> contextProvider,
            ProductCsvRowValidator rowValidator) {
        if (contextProvider == null) {
            throw new IllegalArgumentException("contextProvider must not be null");
        }
        if (rowValidator == null) {
            throw new IllegalArgumentException("rowValidator must not be null");
        }
        this.contextProvider = contextProvider;
        this.rowValidator = rowValidator;
        this.lifecycleEvents.add("CONSTRUCTOR");
    }

    @PostConstruct
    void init() {
        this.lifecycleEvents.add("POST_CONSTRUCT");
        log.info("ProductBatchImportService initialized");
    }

    @PreDestroy
    void destroy() {
        this.lifecycleEvents.add("PRE_DESTROY");
        log.info("ProductBatchImportService shutting down");
    }

    /**
     * Parses and validates CSV lines formatted as {@code sku,name,category,price,stock} using a fresh
     * {@link ProductImportContext} per invocation.
     */
    public ProductImportSummary importRows(List<String> csvLines) {
        if (csvLines == null) {
            throw new IllegalArgumentException("csvLines must not be null");
        }
        // Lấy prototype bean mới cho từng lô import để tránh dùng chung mutable state trên Singleton
        ProductImportContext context = contextProvider.getObject();

        for (int i = 0; i < csvLines.size(); i++) {
            int rowNumber = i + 1;
            String line = csvLines.get(i);
            if (line == null || line.isBlank()) {
                context.recordFailure(rowNumber, "Blank row");
                continue;
            }
            // Dùng limit -1 để giữ cả cột rỗng ở cuối dòng CSV (ví dụ "SKU-1,Laptop,TECH,1000,")
            String[] parts = line.split(",", -1);
            if (parts.length != 5) {
                context.recordFailure(rowNumber, "Expected 5 columns");
                continue;
            }
            if (parts[1].isBlank() || parts[2].isBlank()) {
                context.recordFailure(rowNumber, "Name and category must not be blank");
                continue;
            }
            String sku = parts[0].strip();
            try {
                BigDecimal price = new BigDecimal(parts[3].strip());
                int stock = Integer.parseInt(parts[4].strip());
                if (rowValidator.isValidRow(sku, price, stock)) {
                    context.recordSuccess();
                } else {
                    context.recordFailure(rowNumber, "Invalid product data");
                }
            } catch (NumberFormatException ex) {
                context.recordFailure(rowNumber, "Invalid numeric value");
            }
        }
        return context.toSummary();
    }

    public List<String> getLifecycleEvents() {
        return List.copyOf(lifecycleEvents);
    }

    void recordLifecycleEvent(String stage) {
        lifecycleEvents.add(stage);
    }
}
