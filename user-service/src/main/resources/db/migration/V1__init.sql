-- user-service: initial schema (ecom_users).
-- Generated from the schema Hibernate created on an empty MySQL 8.4 database,
-- so it matches the JPA entities exactly. From here on, schema changes are new
-- versioned files (V2__..., V3__...), never edits to this one.

CREATE TABLE `users` (
  `user_id` binary(16) NOT NULL,
  `created_at` datetime(6) NOT NULL,
  `updated_at` datetime(6) NOT NULL,
  `account_locked` bit(1) NOT NULL,
  `email` varchar(254) NOT NULL,
  `enabled` bit(1) NOT NULL,
  `failed_login_attempts` int NOT NULL,
  `first_name` varchar(100) NOT NULL,
  `last_name` varchar(100) NOT NULL,
  `lock_expires_at` datetime(6) DEFAULT NULL,
  `locked_at` datetime(6) DEFAULT NULL,
  `password_hash` varchar(255) NOT NULL,
  `role` enum('ROLE_ADMIN','ROLE_USER') NOT NULL,
  PRIMARY KEY (`user_id`),
  UNIQUE KEY `UK6dotkott2kjsp8vw4d0m25fb7` (`email`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `refresh_sessions` (
  `session_id` binary(16) NOT NULL,
  `created_at` datetime(6) NOT NULL,
  `updated_at` datetime(6) NOT NULL,
  `expires_at` datetime(6) NOT NULL,
  `family_id` binary(16) NOT NULL,
  `ip_address` varchar(45) DEFAULT NULL,
  `last_used_at` datetime(6) DEFAULT NULL,
  `replaced_by_session_id` binary(16) DEFAULT NULL,
  `revoked_at` datetime(6) DEFAULT NULL,
  `token_hash` varchar(64) NOT NULL,
  `user_agent` varchar(1000) DEFAULT NULL,
  `user_id` binary(16) NOT NULL,
  PRIMARY KEY (`session_id`),
  UNIQUE KEY `UK8dm8ib9n3bwiy2fjx1411w08d` (`token_hash`),
  KEY `idx_refresh_session_user_id` (`user_id`),
  KEY `idx_refresh_session_family_id` (`family_id`),
  CONSTRAINT `FK9ndfh1op1iy3xuqyi6gxkseg0` FOREIGN KEY (`user_id`) REFERENCES `users` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
