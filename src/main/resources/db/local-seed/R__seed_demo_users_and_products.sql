-- R__seed_demo_users_and_products: Repeatable local-only seed (only executed when SPRING_PROFILES_ACTIVE=dev)
-- Tuyệt đối không đặt trong db/migration/ để tránh tự tạo tài khoản demo có mật khẩu công khai trên Staging/Production.

INSERT IGNORE INTO users (username, password_hash, full_name, status) VALUES
('admin', '$2a$10$KpSiXVcd3d..vSYOgvJLR.A19Ah7dQmS1OZxTPUkPVhWniHWhE9FK', 'Portal Administrator', 'ACTIVE'),
('staff', '$2a$10$T/iDYdCvEhT6PNLOLgMgweBkpw8M9RXc1I/Su7xrRyq.1cDDpYgmy', 'Operations Staff', 'ACTIVE'),
('customer', '$2a$10$cC1ADYIo5LkrDLQxWeK9qefnP.4wP/H8RMfTUWLc1mBKO5P0QcBtC', 'Demo Customer', 'ACTIVE'),
('locked_user', '$2a$10$ypUTEPVlcG3BIM1Woq9EUO2CqYIGEh3ctG9Dl7ByJcfpIGhlXT1dC', 'Locked Demo Account', 'LOCKED');

INSERT IGNORE INTO user_roles (user_id, role_id)
SELECT u.id, r.id
  FROM users u
  JOIN roles r ON (
        (u.username = 'admin' AND r.code = 'ROLE_ADMIN')
     OR (u.username = 'staff' AND r.code = 'ROLE_STAFF')
     OR (u.username = 'customer' AND r.code = 'ROLE_CUSTOMER')
     OR (u.username = 'locked_user' AND r.code = 'ROLE_CUSTOMER')
  );

INSERT IGNORE INTO products (sku, name, category, price, stock, status, version) VALUES
('LAPTOP-MACBOOK-M3', 'MacBook Pro 14 M3 Pro 18GB/512GB', 'LAPTOP', 52000000.00, 8, 'ACTIVE', 0),
('ACCESSORY-KEYCHRON-Q1', 'Keychron Q1 Pro Wireless Mechanical Keyboard', 'ACCESSORY', 4500000.00, 25, 'ACTIVE', 0),
('PHONE-GALAXY-S24U', 'Samsung Galaxy S24 Ultra 256GB', 'SMARTPHONE', 31000000.00, 0, 'OUT_OF_STOCK', 0),
('MONITOR-LG-LEGACY24', 'LG UltraGear 24 Legacy Edition', 'MONITOR', 5200000.00, 3, 'DISCONTINUED', 0);
