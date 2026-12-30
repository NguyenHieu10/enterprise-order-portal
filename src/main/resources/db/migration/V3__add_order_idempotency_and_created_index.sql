-- V3: Add DB-level idempotency unique key and default listing sort index on orders
-- Không dùng USE <db>; để tương thích cả Docker local lẫn Testcontainers.

ALTER TABLE orders
    ADD COLUMN idempotency_key VARCHAR(64) NULL AFTER order_code,
    ADD UNIQUE KEY uk_orders_customer_idempotency (customer_id, idempotency_key),
    ADD KEY idx_orders_created_at (created_at, id);
