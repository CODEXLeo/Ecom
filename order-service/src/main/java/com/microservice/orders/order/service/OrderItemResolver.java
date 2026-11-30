package com.microservice.orders.order.service;

import com.microservice.orders.config.properties.OrderProperties;
import com.microservice.orders.exception.DownstreamServiceException;
import com.microservice.orders.exception.EmptyOrderException;
import com.microservice.orders.integration.product.ProductClient;
import com.microservice.orders.integration.product.dto.ProductSnapshot;
import com.microservice.orders.order.dto.request.CreateOrderRequest;
import com.microservice.orders.order.dto.request.OrderItemRequest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Checks the requested lines and prices each one from the product service. Prices always come
 * from the product snapshot, never from the client.
 */
@Component
class OrderItemResolver {

    private final ProductClient productClient;
    private final OrderProperties orderProperties;

    OrderItemResolver(ProductClient productClient, OrderProperties orderProperties) {
        this.productClient = productClient;
        this.orderProperties = orderProperties;
    }

    List<ResolvedItem> resolve(CreateOrderRequest request) {
        if (request.items().size() > orderProperties.maxItemsPerOrder()) {
            throw new IllegalArgumentException(
                    "Order cannot contain more than " + orderProperties.maxItemsPerOrder() + " items");
        }
        Set<UUID> productIds = new HashSet<>();
        List<ResolvedItem> resolved = new ArrayList<>(request.items().size());
        for (OrderItemRequest item : request.items()) {
            if (item == null) {
                throw new IllegalArgumentException("Order item must not be null");
            }
            if (item.productId() == null) {
                throw new IllegalArgumentException("Product ID must not be null");
            }
            if (item.quantity() == null || item.quantity() <= 0) {
                throw new IllegalArgumentException("Order item quantity must be positive");
            }
            if (item.quantity() > orderProperties.maxQuantityPerItem()) {
                throw new IllegalArgumentException("Quantity for product " + item.productId()
                        + " cannot exceed " + orderProperties.maxQuantityPerItem());
            }
            if (!productIds.add(item.productId())) {
                throw new IllegalArgumentException("Duplicate product in order: " + item.productId());
            }
            ProductSnapshot snapshot = productClient.getProductSnapshot(item.productId());
            if (snapshot == null) {
                throw new DownstreamServiceException(
                        "Product Service returned no snapshot for product " + item.productId());
            }
            resolved.add(new ResolvedItem(item, snapshot));
        }
        validateSameCurrency(resolved);
        return resolved;
    }

    private static void validateSameCurrency(List<ResolvedItem> resolvedItems) {
        if (resolvedItems.isEmpty()) {
            throw new EmptyOrderException("Order must contain at least one item");
        }
        String currency = normalizeCurrency(resolvedItems.get(0).snapshot().currency());
        for (ResolvedItem item : resolvedItems) {
            if (!currency.equals(normalizeCurrency(item.snapshot().currency()))) {
                throw new IllegalArgumentException("All order items must use the same currency");
            }
        }
    }

    private static String normalizeCurrency(String currency) {
        if (currency == null || currency.isBlank()) {
            throw new IllegalArgumentException("Currency is required");
        }
        return currency.trim().toUpperCase();
    }
}
