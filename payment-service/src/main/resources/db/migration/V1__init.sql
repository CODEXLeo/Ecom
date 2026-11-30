-- payment-service: initial schema (ecom_payments).
-- Generated from the schema Hibernate created on an empty MySQL 8.4 database,
-- so it matches the JPA entities exactly. From here on, schema changes are new
-- versioned files (V2__..., V3__...), never edits to this one.

CREATE TABLE `payments` (
  `payment_id` binary(16) NOT NULL,
  `amount` decimal(19,2) NOT NULL,
  `authorized_at` datetime(6) DEFAULT NULL,
  `captured_at` datetime(6) DEFAULT NULL,
  `created_at` datetime(6) NOT NULL,
  `currency` varchar(3) NOT NULL,
  `failure_code` varchar(100) DEFAULT NULL,
  `failure_message` varchar(500) DEFAULT NULL,
  `order_id` binary(16) NOT NULL,
  `payment_method` enum('CARD','COD','NET_BANKING','UPI','WALLET') NOT NULL,
  `provider_payment_id` varchar(150) DEFAULT NULL,
  `refunded_at` datetime(6) DEFAULT NULL,
  `status` enum('AUTHORIZED','CAPTURED','FAILED','PENDING','REFUNDED','VOIDED') NOT NULL,
  `updated_at` datetime(6) NOT NULL,
  `user_id` binary(16) NOT NULL,
  `version` bigint NOT NULL,
  `voided_at` datetime(6) DEFAULT NULL,
  PRIMARY KEY (`payment_id`),
  UNIQUE KEY `uk_payment_order_id` (`order_id`)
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
  UNIQUE KEY `uk_payment_idempotency_user_key` (`user_id`,`idempotency_key`),
  KEY `idx_payment_idempotency_status_expiry` (`status`,`expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `mock_provider_payments` (
  `provider_payment_id` varchar(150) NOT NULL,
  `amount` decimal(19,2) NOT NULL,
  `created_at` datetime(6) NOT NULL,
  `currency` varchar(3) NOT NULL,
  `order_id` binary(16) NOT NULL,
  `payment_id` binary(16) NOT NULL,
  `payment_method` enum('CARD','COD','NET_BANKING','UPI','WALLET') NOT NULL,
  `status` enum('AUTHORIZED','CAPTURED','REFUNDED','VOIDED') NOT NULL,
  `updated_at` datetime(6) NOT NULL,
  `version` bigint NOT NULL,
  PRIMARY KEY (`provider_payment_id`),
  KEY `idx_mock_provider_payment_order` (`order_id`),
  KEY `idx_mock_provider_payment_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `mock_provider_operations` (
  `operation_id` binary(16) NOT NULL,
  `created_at` datetime(6) NOT NULL,
  `failure_code` varchar(100) DEFAULT NULL,
  `failure_message` varchar(500) DEFAULT NULL,
  `idempotency_key` varchar(200) NOT NULL,
  `operation_type` enum('AUTHORIZE','CAPTURE','REFUND','VOID') NOT NULL,
  `provider_payment_id` varchar(150) DEFAULT NULL,
  `request_hash` varchar(64) NOT NULL,
  `successful` bit(1) NOT NULL,
  `updated_at` datetime(6) NOT NULL,
  `version` bigint NOT NULL,
  PRIMARY KEY (`operation_id`),
  UNIQUE KEY `uk_mock_provider_operation_key` (`operation_type`,`idempotency_key`),
  KEY `idx_mock_provider_operation_payment` (`provider_payment_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
