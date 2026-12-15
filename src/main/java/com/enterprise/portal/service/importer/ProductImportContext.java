package com.enterprise.portal.service.importer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

/**
 * Per-job mutable import context scoped as a Spring prototype bean so concurrent CSV imports
 * never share counters or error lists.
 */
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class ProductImportContext {

    private final String batchId = "IMP-" + UUID.randomUUID().toString().substring(0, 8);
    private final Instant startedAt = Instant.now();
    private final List<String> errors = new ArrayList<>();
    private int totalRows;
    private int successCount;

    public String getBatchId() {
        return batchId;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void recordSuccess() {
        this.totalRows++;
        this.successCount++;
    }

    public void recordFailure(int rowNumber, String reason) {
        this.totalRows++;
        String normalizedReason = (reason == null || reason.isBlank()) ? "Invalid row" : reason.strip();
        this.errors.add("Row " + rowNumber + ": " + normalizedReason);
    }

    public ProductImportSummary toSummary() {
        return new ProductImportSummary(
                this.batchId,
                this.totalRows,
                this.successCount,
                this.errors.size(),
                List.copyOf(this.errors),
                Instant.now());
    }
}
