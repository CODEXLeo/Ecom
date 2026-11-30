-- order-service: initial schema (ecom_orders).
-- Generated from the schema Hibernate created on an empty MySQL 8.4 database,
-- so it matches the JPA entities exactly. From here on, schema changes are new
-- versioned files (V2__..., V3__...), never edits to this one.

CREATE TABLE `orders` (
  `order_id` binary(16) NOT NULL,
  `cancellation_reason` varchar(500) DEFAULT NULL,
  `cancelled_at` datetime(6) DEFAULT NULL,
  `created_at` datetime(6) NOT NULL,
  `currency` varchar(3) NOT NULL,
  `payment_id` binary(16) DEFAULT NULL,
  `payment_method` enum('CARD','COD','NET_BANKING','UPI','WALLET') NOT NULL,
  `payment_status` enum('AUTHORIZED','CAPTURED','FAILED','NOT_REQUIRED','PENDING','REFUNDED','VOIDED') NOT NULL,
  `status` enum('CANCELLED','CONFIRMED','DELIVERED','PENDING','PLACED','PROCESSING','SHIPPED') NOT NULL,
  `subtotal` decimal(19,2) NOT NULL,
  `total_amount` decimal(19,2) NOT NULL,
  `updated_at` datetime(6) NOT NULL,
  `user_id` binary(16) NOT NULL,
  `version` bigint NOT NULL,
  PRIMARY KEY (`order_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order_items` (
  `order_item_id` binary(16) NOT NULL,
  `currency_snapshot` varchar(3) NOT NULL,
  `inventory_reservation_id` binary(16) DEFAULT NULL,
  `line_total` decimal(19,2) NOT NULL,
  `product_id` binary(16) NOT NULL,
  `product_name_snapshot` varchar(150) NOT NULL,
  `quantity` int NOT NULL,
  `unit_price_snapshot` decimal(19,2) NOT NULL,
  `order_id` binary(16) NOT NULL,
  PRIMARY KEY (`order_item_id`),
  UNIQUE KEY `UKmypkfycpikjfw11g13x25im3e` (`inventory_reservation_id`),
  KEY `FKbioxgbv59vetrxe0ejfubep1w` (`order_id`),
  CONSTRAINT `FKbioxgbv59vetrxe0ejfubep1w` FOREIGN KEY (`order_id`) REFERENCES `orders` (`order_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `idempotency_records` (
  `idempotency_record_id` binary(16) NOT NULL,
  `created_at` datetime(6) NOT NULL,
  `expires_at` datetime(6) NOT NULL,
  `idempotency_key` varchar(128) NOT NULL,
  `request_hash` varchar(64) NOT NULL,
  `response_body` longtext,
  `response_status` int DEFAULT NULL,
  `status` enum('COMPLETED','IN_PROGRESS') NOT NULL,
  `updated_at` datetime(6) NOT NULL,
  `user_id` binary(16) NOT NULL,
  `version` bigint NOT NULL,
  PRIMARY KEY (`idempotency_record_id`),
  UNIQUE KEY `uk_idempotency_user_key` (`user_id`,`idempotency_key`),
  KEY `idx_idempotency_status_expiry` (`status`,`expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
