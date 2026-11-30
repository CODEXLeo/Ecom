package com.microservice.orders.order.service;

import com.microservice.orders.order.entity.PaymentStatus;
import java.util.List;
import java.util.UUID;

/** What has to be undone to cancel an order, read under the order's row lock. */
record CancellationPlan(
        UUID orderId,
        UUID paymentId,
        PaymentStatus paymentStatus,
        String reason,
        List<UUID> reservationIds) {
}
