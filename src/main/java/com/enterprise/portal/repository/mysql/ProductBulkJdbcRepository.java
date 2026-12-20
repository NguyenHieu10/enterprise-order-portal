package com.enterprise.portal.repository.mysql;

import com.enterprise.portal.entity.mysql.Product;
import com.enterprise.portal.entity.mysql.ProductStatus;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * JDBC batch writer for bulk {@link Product} inserts, bypassing Hibernate's {@code GenerationType.IDENTITY}
 * batching restriction while leveraging MySQL {@code rewriteBatchedStatements=true}.
 */
@Repository
@RequiredArgsConstructor
public class ProductBulkJdbcRepository {

    public static final int DEFAULT_BATCH_SIZE = 50;

    private static final String INSERT_PRODUCT_SQL = """
            INSERT INTO products (sku, name, category, price, stock, status, version, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?)
            """;

    private final JdbcTemplate jdbcTemplate;

    /**
     * Inserts {@code products} in fixed-size JDBC batches and returns total rows inserted.
     */
    public int batchInsertProducts(List<Product> products, int batchSize) {
        if (products == null) {
            throw new IllegalArgumentException("products must not be null");
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        if (products.isEmpty()) {
            return 0;
        }

        LocalDateTime now = LocalDateTime.now();
        int inserted = 0;

        // Tự cắt chunk theo batchSize và dùng BatchPreparedStatementSetter để tránh overload bị deprecate từ Spring 7
        for (int start = 0; start < products.size(); start += batchSize) {
            int end = Math.min(start + batchSize, products.size());
            List<Product> chunk = products.subList(start, end);

            int[] batchCounts = jdbcTemplate.batchUpdate(INSERT_PRODUCT_SQL, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    Product product = chunk.get(i);
                    ps.setString(1, product.getSku());
                    ps.setString(2, product.getName());
                    ps.setString(3, product.getCategory());
                    ps.setBigDecimal(4, product.getPrice());
                    ps.setInt(5, product.getStock() != null ? product.getStock() : 0);
                    ps.setString(6, (product.getStatus() != null ? product.getStatus() : ProductStatus.ACTIVE).name());
                    ps.setTimestamp(7, Timestamp.valueOf(product.getCreatedAt() != null ? product.getCreatedAt() : now));
                    ps.setTimestamp(8, Timestamp.valueOf(product.getUpdatedAt() != null ? product.getUpdatedAt() : now));
                }

                @Override
                public int getBatchSize() {
                    return chunk.size();
                }
            });

            for (int count : batchCounts) {
                if (count == Statement.SUCCESS_NO_INFO) {
                    // MySQL rewriteBatchedStatements=true trả về -2 thay vì 1 khi gộp multi-value INSERT
                    inserted++;
                } else if (count > 0) {
                    inserted += count;
                }
            }
        }
        return inserted;
    }
}
