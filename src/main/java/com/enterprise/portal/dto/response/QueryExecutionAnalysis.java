package com.enterprise.portal.dto.response;

import java.util.List;

/**
 * Combined MySQL {@code EXPLAIN} rows and {@code EXPLAIN ANALYZE} execution tree for a read-only query.
 */
public record QueryExecutionAnalysis(
        List<ExplainPlanRow> explainRows,
        String explainAnalyzeTree) {

    public QueryExecutionAnalysis {
        explainRows = explainRows != null ? List.copyOf(explainRows) : List.of();
        explainAnalyzeTree = explainAnalyzeTree != null ? explainAnalyzeTree : "";
    }

    public ExplainPlanRow primaryRow() {
        if (explainRows.isEmpty()) {
            throw new IllegalStateException("No EXPLAIN rows were returned");
        }
        return explainRows.get(0);
    }
}
