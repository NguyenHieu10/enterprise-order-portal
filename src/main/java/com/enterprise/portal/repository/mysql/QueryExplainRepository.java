package com.enterprise.portal.repository.mysql;

import com.enterprise.portal.dto.response.ExplainPlanRow;
import com.enterprise.portal.dto.response.QueryExecutionAnalysis;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Diagnostic JDBC repository executing MySQL {@code EXPLAIN}, {@code EXPLAIN ANALYZE},
 * and whitelisted {@code ANALYZE TABLE} commands for query plan verification.
 */
@Repository
@RequiredArgsConstructor
public class QueryExplainRepository {

    private static final Set<String> ALLOWED_TABLES = Set.of("products", "orders", "order_items");
    private static final Pattern SELECT_START_PATTERN = Pattern.compile(
            "^SELECT\\s+.*",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    // Dùng ranh giới từ \b để chặn từ khóa ghi/khóa (gồm cả comment '#' và LOCK IN SHARE MODE của MySQL) mà không chặn nhầm updated_at
    private static final Pattern FORBIDDEN_SQL_PATTERN = Pattern.compile(
            "(?i)(;|--|#|"
                    + "/\\*|\\*/|"
                    + "\\b(INSERT|UPDATE|DELETE|DROP|ALTER|TRUNCATE|CREATE|REPLACE|GRANT|REVOKE|CALL|LOAD|"
                    + "INTO\\s+OUTFILE|INTO\\s+DUMPFILE|FOR\\s+UPDATE|FOR\\s+SHARE|LOCK\\s+IN\\s+SHARE\\s+MODE)\\b)");

    private final JdbcTemplate jdbcTemplate;

    /**
     * Runs {@code EXPLAIN} on a validated read-only {@code SELECT} query.
     */
    public List<ExplainPlanRow> explain(String selectSql, Object... params) {
        String normalizedSql = validateReadOnlySelect(selectSql);
        List<ExplainPlanRow> rows = jdbcTemplate.query(
                "EXPLAIN " + normalizedSql,
                this::mapExplainRow,
                params);
        return List.copyOf(rows);
    }

    /**
     * Runs {@code EXPLAIN ANALYZE} on a validated read-only {@code SELECT} query and returns the execution tree.
     */
    public String explainAnalyze(String selectSql, Object... params) {
        String normalizedSql = validateReadOnlySelect(selectSql);
        List<String> lines = jdbcTemplate.query(
                "EXPLAIN ANALYZE " + normalizedSql,
                (rs, rowNum) -> rs.getString(1),
                params);
        return String.join("\n", lines);
    }

    /**
     * Executes both {@code EXPLAIN} and {@code EXPLAIN ANALYZE} for the same query.
     */
    public QueryExecutionAnalysis analyzeQuery(String selectSql, Object... params) {
        List<ExplainPlanRow> rows = explain(selectSql, params);
        String tree = explainAnalyze(selectSql, params);
        return new QueryExecutionAnalysis(rows, tree);
    }

    /**
     * Refreshes InnoDB index cardinality statistics for a whitelisted portal table.
     */
    public void refreshTableStatistics(String tableName) {
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalArgumentException("tableName must not be blank");
        }
        String normalizedTable = tableName.strip().toLowerCase(Locale.ROOT);
        if (!ALLOWED_TABLES.contains(normalizedTable)) {
            throw new IllegalArgumentException("Table is not whitelisted: " + tableName);
        }
        // ANALYZE TABLE trên MySQL trả về ResultSet nên dùng queryForList để tiêu thụ sạch kết quả
        jdbcTemplate.queryForList("ANALYZE TABLE " + normalizedTable);
    }

    private String validateReadOnlySelect(String selectSql) {
        if (selectSql == null || selectSql.isBlank()) {
            throw new IllegalArgumentException("selectSql must not be blank");
        }
        String normalized = selectSql.strip();
        if (!SELECT_START_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException("Only single read-only SELECT statements are allowed");
        }
        if (FORBIDDEN_SQL_PATTERN.matcher(normalized).find()) {
            throw new IllegalArgumentException("Query contains forbidden SQL tokens");
        }
        return normalized;
    }

    private ExplainPlanRow mapExplainRow(ResultSet rs, int rowNum) throws SQLException {
        String rawKeyLen = rs.getString("key_len");
        Integer keyLen = (rawKeyLen == null || rawKeyLen.isBlank())
                ? null
                : Integer.valueOf(rawKeyLen.strip());

        // MySQL driver có thể trả BigInteger hoặc Long cho cột unsigned rows nên ép an toàn qua Number
        Object rawRows = rs.getObject("rows");
        Long estimatedRows = rawRows instanceof Number number ? number.longValue() : null;

        Object rawFiltered = rs.getObject("filtered");
        Double filtered = rawFiltered instanceof Number number ? number.doubleValue() : null;

        return new ExplainPlanRow(
                rs.getString("table"),
                rs.getString("type"),
                rs.getString("possible_keys"),
                rs.getString("key"),
                keyLen,
                estimatedRows,
                filtered,
                rs.getString("Extra"));
    }
}
