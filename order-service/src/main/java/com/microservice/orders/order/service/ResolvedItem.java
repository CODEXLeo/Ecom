package com.microservice.orders.order.service;

import com.microservice.orders.integration.product.dto.ProductSnapshot;
import com.microservice.orders.order.dto.request.OrderItemRequest;

/** A requested order line together with the product data it was priced from. */
record ResolvedItem(OrderItemRequest request, ProductSnapshot snapshot) {
}
