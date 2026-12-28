package com.enterprise.portal.observability;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Read-only diagnostic repository querying MySQL 8.0 {@code performance_schema} SQL digests
 * and global connection/slow-log server variables for profiling and HikariCP verification.
 */
@Repository
public class MysqlSlowQueryDiagnosticsRepository {

    public static final int MAX_DIGEST_LIMIT = 50;

    private static final String TOP_SLOW_DIGESTS_SQL = """
            SELECT SCHEMA_NAME,
                   DIGEST_TEXT,
                   COUNT_STAR,
                   ROUND(AVG_TIMER_WAIT / 1000000000, 2) AS avg_ms,
                   ROUND(MAX_TIMER_WAIT / 1000000000, 2) AS max_ms,
                   SUM_ROWS_EXAMINED,
                   SUM_NO_INDEX_USED
              FROM performance_schema.events_statements_summary_by_digest
             WHERE SCHEMA_NAME = ?
               AND DIGEST_TEXT IS NOT NULL
             ORDER BY AVG_TIMER_WAIT DESC, MAX_TIMER_WAIT DESC
             LIMIT ?
            """;

    private final JdbcTemplate jdbcTemplate;

    public MysqlSlowQueryDiagnosticsRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    public List<SlowQueryDigestRow> findTopSlowDigests(String schemaName, int limit) {
        if (schemaName == null || schemaName.isBlank()) {
            throw new IllegalArgumentException("schemaName must not be blank");
        }
        if (limit < 1 || limit > MAX_DIGEST_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_DIGEST_LIMIT);
        }

        // MySQL performance_schema lưu AVG_TIMER_WAIT / MAX_TIMER_WAIT theo picosecond (chia 10^9 ra mili-giây)
        return jdbcTemplate.query(
                TOP_SLOW_DIGESTS_SQL,
                (rs, rowNum) -> {
                    // Đọc mỗi cột đúng 1 lần theo đúng JDBC spec thay vì gọi rs.getString lặp lại
                    String schema = rs.getString("SCHEMA_NAME");
                    String digest = rs.getString("DIGEST_TEXT");
                    return new SlowQueryDigestRow(
                            schema != null ? schema : "",
                            digest != null ? digest : "",
                            rs.getLong("COUNT_STAR"),
                            rs.getDouble("avg_ms"),
                            rs.getDouble("max_ms"),
                            rs.getLong("SUM_ROWS_EXAMINED"),
                            rs.getLong("SUM_NO_INDEX_USED"));
                },
                schemaName.strip(),
                limit);
    }

    public long readWaitTimeoutSeconds() {
        Long waitTimeout = jdbcTemplate.queryForObject("SELECT @@GLOBAL.wait_timeout", Long.class);
        return waitTimeout != null ? waitTimeout : 0L;
    }

    public boolean isSlowQueryLogEnabled() {
        String rawValue = jdbcTemplate.queryForObject("SELECT @@GLOBAL.slow_query_log", String.class);
        if (rawValue == null) {
            return false;
        }
        String normalized = rawValue.strip().toUpperCase(Locale.ROOT);
        return "1".equals(normalized) || "ON".equals(normalized) || "TRUE".equals(normalized);
    }
}
