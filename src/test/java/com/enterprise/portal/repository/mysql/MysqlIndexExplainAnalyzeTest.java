package com.enterprise.portal.repository.mysql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.enterprise.portal.dto.response.ExplainPlanRow;
import com.enterprise.portal.dto.response.QueryExecutionAnalysis;
import com.enterprise.portal.entity.mysql.OrderStatus;
import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Empirical MySQL 8.0 indexing tests verifying Leftmost Prefix, Covering Index, and index-breaking
 * anti-patterns with {@code EXPLAIN} and {@code EXPLAIN ANALYZE} on thousands of synthetic rows.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({QueryExplainRepository.class, ProductBulkJdbcRepository.class})
class MysqlIndexExplainAnalyzeTest {

    private static final String PRODUCT_SKU_PREFIX = "EXP-IDX-";
    private static final String ORDER_CODE_PREFIX = "ORD-IDX-";
    private static final int SYNTHETIC_PRODUCT_COUNT = 3_000;
    private static final int SYNTHETIC_ORDER_COUNT = 2_000;

    private final QueryExplainRepository queryExplainRepository;
    private final ProductBulkJdbcRepository productBulkJdbcRepository;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    MysqlIndexExplainAnalyzeTest(
            QueryExplainRepository queryExplainRepository,
            ProductBulkJdbcRepository productBulkJdbcRepository,
            JdbcTemplate jdbcTemplate) {
        this.queryExplainRepository = queryExplainRepository;
        this.productBulkJdbcRepository = productBulkJdbcRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    @BeforeEach
    void cleanSyntheticDataBefore() {
        cleanupSyntheticRows();
    }

    @AfterEach
    void cleanSyntheticDataAfter() {
        // Vì @Transactional(NOT_SUPPORTED) do ANALYZE TABLE gây implicit commit, luôn dọn sạch theo prefix mà không đụng seed V2
        cleanupSyntheticRows();
    }

    @Test
    void compositeIndexHitsLeftmostPrefixRangeScanWithoutFilesort() {
        seedSyntheticProducts(SYNTHETIC_PRODUCT_COUNT);

        // Truy vấn đi đúng thứ tự Leftmost Prefix (category =, status =, price BETWEEN) + ORDER BY price ASC
        String sql = """
                SELECT id, sku, name, price
                  FROM products
                 WHERE category = ?
                   AND status = ?
                   AND price BETWEEN ? AND ?
                 ORDER BY price ASC
                """;
        QueryExecutionAnalysis analysis = queryExplainRepository.analyzeQuery(
                sql, "IDX_CAT_3", ProductStatus.ACTIVE.name(), new BigDecimal("100.00"), new BigDecimal("300.00"));
        ExplainPlanRow row = analysis.primaryRow();

        assertEquals("idx_products_category_status_price", row.keyUsed());
        assertEquals("range", row.accessType());
        assertFalse(row.isFullTableScan());
        assertFalse(row.usesFilesort());
        assertNotNull(row.estimatedRows());
        assertTrue(row.estimatedRows() < 200L);
        assertTrue(analysis.explainAnalyzeTree().contains("idx_products_category_status_price"));
        assertTrue(analysis.explainAnalyzeTree().contains("actual time="));
    }

    @Test
    void skippingLeadingColumnBreaksLeftmostPrefixAndFallsBackToFullTableScan() {
        seedSyntheticProducts(SYNTHETIC_PRODUCT_COUNT);

        // Truy vấn chuẩn có cột dẫn đầu category để làm mốc đối chiếu số dòng quét
        String indexedSql = """
                SELECT id, sku, name, price
                  FROM products
                 WHERE category = ?
                   AND status = ?
                   AND price BETWEEN ? AND ?
                """;
        ExplainPlanRow indexedRow = queryExplainRepository.explain(
                indexedSql, "IDX_CAT_3", ProductStatus.ACTIVE.name(), new BigDecimal("100.00"), new BigDecimal("300.00"))
                .get(0);

        // Bỏ qua cột dẫn đầu category -> phá quy tắc Leftmost Prefix, MySQL rơi về Full Table Scan (type = ALL)
        String brokenSql = """
                SELECT id, sku, name, price
                  FROM products
                 WHERE status = ?
                   AND price BETWEEN ? AND ?
                """;
        QueryExecutionAnalysis brokenAnalysis = queryExplainRepository.analyzeQuery(
                brokenSql, ProductStatus.ACTIVE.name(), new BigDecimal("100.00"), new BigDecimal("300.00"));
        ExplainPlanRow brokenRow = brokenAnalysis.primaryRow();

        assertTrue(brokenRow.isFullTableScan());
        assertNull(brokenRow.keyUsed());
        assertNotNull(brokenRow.estimatedRows());
        assertNotNull(indexedRow.estimatedRows());
        assertTrue(brokenRow.estimatedRows() > indexedRow.estimatedRows() * 10L);
        assertTrue(brokenAnalysis.explainAnalyzeTree().toLowerCase(Locale.ROOT).contains("table scan"));
    }

    @Test
    void orderStepOnePaginationQueryUsesCoveringIndexWithoutClusteredLookupOrFilesort() {
        seedSyntheticOrders(SYNTHETIC_ORDER_COUNT);

        // Câu SQL Bước 1 của Two-Step Pagination: InnoDB Secondary Index tự chứa sẵn PK id -> Covering Index thuần
        String sql = """
                SELECT id
                  FROM orders
                 WHERE customer_id = ?
                   AND status = ?
                   AND created_at >= ?
                 ORDER BY created_at DESC
                """;
        QueryExecutionAnalysis analysis = queryExplainRepository.analyzeQuery(
                sql,
                90_005L,
                OrderStatus.CONFIRMED.name(),
                Timestamp.valueOf(LocalDateTime.of(2026, 1, 1, 0, 0)));
        ExplainPlanRow row = analysis.primaryRow();

        assertEquals("idx_orders_customer_status_created", row.keyUsed());
        assertFalse(row.isFullTableScan());
        assertTrue(row.usesCoveringIndex());
        assertFalse(row.usesFilesort());
        assertTrue(analysis.explainAnalyzeTree().contains("Covering index"));
        assertTrue(analysis.explainAnalyzeTree().contains("idx_orders_customer_status_created"));
    }

    @Test
    void functionOnIndexedColumnAndLeadingWildcardDegradeIndexUsage() {
        seedSyntheticProducts(SYNTHETIC_PRODUCT_COUNT);
        seedSyntheticOrders(SYNTHETIC_ORDER_COUNT);

        // 1. Non-SARGable YEAR(created_at) = 2026 làm cột created_at không tham gia tìm kiếm B-Tree (key_len nhỏ hơn)
        String nonSargableSql = """
                SELECT id, order_code, total_amount
                  FROM orders
                 WHERE customer_id = ?
                   AND status = ?
                   AND YEAR(created_at) = 2026
                """;
        String sargableSql = """
                SELECT id, order_code, total_amount
                  FROM orders
                 WHERE customer_id = ?
                   AND status = ?
                   AND created_at >= ?
                   AND created_at < ?
                """;
        QueryExecutionAnalysis nonSargable = queryExplainRepository.analyzeQuery(
                nonSargableSql, 90_005L, OrderStatus.CONFIRMED.name());
        QueryExecutionAnalysis sargable = queryExplainRepository.analyzeQuery(
                sargableSql,
                90_005L,
                OrderStatus.CONFIRMED.name(),
                Timestamp.valueOf(LocalDateTime.of(2026, 1, 1, 0, 0)),
                Timestamp.valueOf(LocalDateTime.of(2027, 1, 1, 0, 0)));

        assertNotNull(nonSargable.primaryRow().keyLen());
        assertNotNull(sargable.primaryRow().keyLen());
        assertTrue(nonSargable.primaryRow().keyLen() < sargable.primaryRow().keyLen());
        // YEAR(created_at) ép MySQL phải lọc bằng biểu thức hàm (Filter / index condition) thay vì dùng B-Tree range
        String nonSargableTree = nonSargable.explainAnalyzeTree().toLowerCase(Locale.ROOT);
        assertTrue(
                nonSargableTree.contains("year(")
                        && (nonSargableTree.contains("filter:") || nonSargableTree.contains("index condition:")),
                () -> "Unexpected EXPLAIN ANALYZE tree for YEAR(created_at):\n" + nonSargable.explainAnalyzeTree());

        // 2. Leading wildcard '%-0050' không dùng được B-Tree range scan (quét > 2.000 dòng) vs prefix 'EXP-IDX-005%'
        String leadingWildcardSql = "SELECT id, sku, name FROM products WHERE sku LIKE ?";
        ExplainPlanRow leadingWildcardRow = queryExplainRepository.explain(leadingWildcardSql, "%-0050").get(0);
        ExplainPlanRow prefixRow = queryExplainRepository.explain(leadingWildcardSql, "EXP-IDX-005%").get(0);

        assertNotNull(leadingWildcardRow.estimatedRows());
        assertTrue(leadingWildcardRow.estimatedRows() > 2_000L);
        assertEquals("idx_products_sku", prefixRow.keyUsed());
        assertEquals("range", prefixRow.accessType());
        assertNotNull(prefixRow.estimatedRows());
        assertTrue(prefixRow.estimatedRows() < 50L);
    }

    @Test
    void queryExplainRepositoryRejectsUnsafeSqlAndNonWhitelistedTables() {
        // Chặn SQL rỗng, lệnh ghi DML/DDL, multi-statement chứa ';', comment SQL và khóa FOR UPDATE
        assertThrows(IllegalArgumentException.class, () -> queryExplainRepository.explain(null));
        assertThrows(IllegalArgumentException.class, () -> queryExplainRepository.explain("   "));
        assertThrows(IllegalArgumentException.class, () -> queryExplainRepository.explain("DELETE FROM products"));
        assertThrows(IllegalArgumentException.class, () -> queryExplainRepository.explain("UPDATE products SET stock = 0"));
        assertThrows(IllegalArgumentException.class, () -> queryExplainRepository.explainAnalyze("DROP TABLE products"));
        assertThrows(IllegalArgumentException.class, () -> queryExplainRepository.explain("SELECT 1; DROP TABLE orders"));
        assertThrows(IllegalArgumentException.class, () -> queryExplainRepository.explain("SELECT * FROM products -- inject"));
        assertThrows(IllegalArgumentException.class, () -> queryExplainRepository.explain("SELECT * FROM products # inject"));
        assertThrows(IllegalArgumentException.class, () -> queryExplainRepository.explain("SELECT * FROM products FOR UPDATE"));
        assertThrows(
                IllegalArgumentException.class,
                () -> queryExplainRepository.explain("SELECT * FROM products LOCK IN SHARE MODE"));

        // Xác nhận câu SELECT hợp lệ có tên cột updated_at không bị regex \bUPDATE\b chặn nhầm
        List<ExplainPlanRow> validRows = queryExplainRepository.explain(
                "SELECT id, updated_at FROM products WHERE id = ?", 1L);
        assertFalse(validRows.isEmpty());

        // Chặn tên bảng ngoài whitelist cho ANALYZE TABLE
        assertThrows(IllegalArgumentException.class, () -> queryExplainRepository.refreshTableStatistics(null));
        assertThrows(IllegalArgumentException.class, () -> queryExplainRepository.refreshTableStatistics("users"));
        assertThrows(
                IllegalArgumentException.class,
                () -> queryExplainRepository.refreshTableStatistics("products; DROP TABLE orders"));

        // Kiểm chứng unit ExplainPlanRow#usesCoveringIndex không bị false-positive với "Using index condition"
        ExplainPlanRow icpRow = new ExplainPlanRow("products", "range", null, "idx", 10, 20L, 100.0, "Using index condition");
        ExplainPlanRow skipScanRow = new ExplainPlanRow("products", "range", null, "idx", 10, 20L, 100.0, "Using index for skip scan");
        ExplainPlanRow coveringWhereRow = new ExplainPlanRow("orders", "range", null, "idx", 10, 20L, 100.0, "Using where; Using index");
        ExplainPlanRow coveringBackwardRow = new ExplainPlanRow(
                "orders", "range", null, "idx", 10, 20L, 100.0, "Using index; Backward index scan");
        ExplainPlanRow fullScanFilesortRow = new ExplainPlanRow("products", "ALL", null, null, null, 3000L, 10.0, "Using where; Using filesort");

        assertFalse(icpRow.usesCoveringIndex());
        assertFalse(skipScanRow.usesCoveringIndex());
        assertTrue(coveringWhereRow.usesCoveringIndex());
        assertTrue(coveringBackwardRow.usesCoveringIndex());
        assertFalse(coveringBackwardRow.usesFilesort());
        assertTrue(fullScanFilesortRow.isFullTableScan());
        assertTrue(fullScanFilesortRow.usesFilesort());
    }

    private void seedSyntheticProducts(int count) {
        ProductStatus[] statuses = {ProductStatus.ACTIVE, ProductStatus.OUT_OF_STOCK, ProductStatus.DISCONTINUED};
        List<Product> products = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            products.add(Product.builder()
                    .sku(String.format("%s%04d", PRODUCT_SKU_PREFIX, i))
                    .name("Synthetic Product " + i)
                    .category("IDX_CAT_" + (i % 10))
                    .price(BigDecimal.valueOf(10 + (i % 100) * 10L).setScale(2))
                    .stock(i % 50)
                    .status(statuses[i % statuses.length])
                    .build());
        }
        productBulkJdbcRepository.batchInsertProducts(products, 500);
        queryExplainRepository.refreshTableStatistics("products");
    }

    private void seedSyntheticOrders(int count) {
        OrderStatus[] statuses = {
                OrderStatus.PENDING,
                OrderStatus.CONFIRMED,
                OrderStatus.PAID,
                OrderStatus.COMPLETED
        };
        LocalDateTime baseTime = LocalDateTime.of(2025, 1, 1, 0, 0);
        String sql = """
                INSERT INTO orders (order_code, customer_id, customer_name, status, total_amount, version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 0, ?, ?)
                """;

        int batchSize = 500;
        for (int start = 0; start < count; start += batchSize) {
            int chunkStart = start;
            int chunkSize = Math.min(batchSize, count - start);
            jdbcTemplate.batchUpdate(sql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    int seq = chunkStart + i + 1;
                    // 20 customer x 4 status = ~25 đơn/nhóm rải đều qua năm 2025 và 2026 để Optimizer ăn index rõ nét
                    long customerId = 90_001L + (seq % 20);
                    OrderStatus status = statuses[(seq / 20) % statuses.length];
                    Timestamp createdAt = Timestamp.valueOf(baseTime.plusDays(seq % 700L));

                    ps.setString(1, String.format("%s%04d", ORDER_CODE_PREFIX, seq));
                    ps.setLong(2, customerId);
                    ps.setString(3, "Synthetic Customer " + customerId);
                    ps.setString(4, status.name());
                    ps.setBigDecimal(5, BigDecimal.valueOf(50 + (seq % 500)).setScale(2));
                    ps.setTimestamp(6, createdAt);
                    ps.setTimestamp(7, createdAt);
                }

                @Override
                public int getBatchSize() {
                    return chunkSize;
                }
            });
        }
        queryExplainRepository.refreshTableStatistics("orders");
    }

    private void cleanupSyntheticRows() {
        jdbcTemplate.update("DELETE FROM products WHERE sku LIKE ?", PRODUCT_SKU_PREFIX + "%");
        jdbcTemplate.update("DELETE FROM orders WHERE order_code LIKE ?", ORDER_CODE_PREFIX + "%");
    }
}
