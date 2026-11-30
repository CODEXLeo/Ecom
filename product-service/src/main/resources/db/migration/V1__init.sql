-- product-service: initial schema (ecom_products).
-- Generated from the schema Hibernate created on an empty MySQL 8.4 database,
-- so it matches the JPA entities exactly. From here on, schema changes are new
-- versioned files (V2__..., V3__...), never edits to this one.

CREATE TABLE `products` (
  `product_id` binary(16) NOT NULL,
  `created_at` datetime(6) NOT NULL,
  `currency` varchar(3) NOT NULL,
  `description` varchar(2000) DEFAULT NULL,
  `name` varchar(150) NOT NULL,
  `price` decimal(19,2) NOT NULL,
  `status` enum('ACTIVE','INACTIVE') NOT NULL,
  `stock_quantity` int NOT NULL,
  `updated_at` datetime(6) NOT NULL,
  `version` bigint NOT NULL,
  PRIMARY KEY (`product_id`),
  KEY `idx_products_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `inventory_reservations` (
  `reservation_id` binary(16) NOT NULL,
  `created_at` datetime(6) NOT NULL,
  `expires_at` datetime(6) NOT NULL,
  `idempotency_key` varchar(200) NOT NULL,
  `order_id` binary(16) NOT NULL,
  `product_id` binary(16) NOT NULL,
  `quantity` int NOT NULL,
  `status` enum('COMMITTED','EXPIRED','RELEASED','RESERVED') NOT NULL,
  `updated_at` datetime(6) NOT NULL,
  `version` bigint NOT NULL,
  PRIMARY KEY (`reservation_id`),
  UNIQUE KEY `UK9uumxc9stdkn6ij0scuu0vfkh` (`idempotency_key`),
  KEY `idx_reservation_order` (`order_id`),
  KEY `idx_reservation_product` (`product_id`),
  KEY `idx_reservation_status_expiry` (`status`,`expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
