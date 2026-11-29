-- One database per service. The image creates the user 'ecom' from MYSQL_USER and MYSQL_PASSWORD
-- before running this file.
CREATE DATABASE IF NOT EXISTS ecom_users;
CREATE DATABASE IF NOT EXISTS ecom_products;
CREATE DATABASE IF NOT EXISTS ecom_orders;
CREATE DATABASE IF NOT EXISTS ecom_payments;
GRANT ALL PRIVILEGES ON ecom_users.* TO 'ecom'@'%';
GRANT ALL PRIVILEGES ON ecom_products.* TO 'ecom'@'%';
GRANT ALL PRIVILEGES ON ecom_orders.* TO 'ecom'@'%';
GRANT ALL PRIVILEGES ON ecom_payments.* TO 'ecom'@'%';
FLUSH PRIVILEGES;
