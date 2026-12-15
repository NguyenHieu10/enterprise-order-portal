package com.enterprise.portal.service.importer;

import java.time.Instant;
import java.util.List;

/**
 * Immutable summary returned after processing a batch of product CSV rows.
 */
public record ProductImportSummary(
        String batchId,
        int totalRows,
        int successCount,
        int failureCount,
        List<String> errors,
        Instant completedAt) {
}
