package com.enterprise.portal.observability;

/**
 * Read-only snapshot of a normalized SQL digest aggregated by MySQL 8.0 {@code performance_schema}.
 */
public record SlowQueryDigestRow(
        String schemaName,
        String digestText,
        long executionCount,
        double avgLatencyMs,
        double maxLatencyMs,
        long rowsExamined,
        long noIndexUsedCount) {
}
