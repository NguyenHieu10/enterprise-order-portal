-- V2: Seed initial roles and sample products

INSERT IGNORE INTO roles (id, code) VALUES
(1, 'ROLE_ADMIN'),
(2, 'ROLE_STAFF'),
(3, 'ROLE_CUSTOMER');

INSERT IGNORE INTO products (id, sku, name, category, price, stock, status, version) VALUES
(1, 'LAPTOP-THINKPAD-X1', 'Lenovo ThinkPad X1 Carbon Gen 11', 'LAPTOP', 42000000.00, 10, 'ACTIVE', 0),
(2, 'PHONE-IPHONE-15PM', 'iPhone 15 Pro Max 256GB', 'SMARTPHONE', 29500000.00, 5, 'ACTIVE', 0),
(3, 'MONITOR-DELL-U2723QE', 'Dell UltraSharp 27 4K USB-C Hub', 'MONITOR', 13500000.00, 1, 'ACTIVE', 0);
