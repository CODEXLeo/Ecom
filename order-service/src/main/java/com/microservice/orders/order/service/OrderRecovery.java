package com.microservice.orders.order.service;

import com.microservice.orders.exception.DownstreamServiceException;
import com.microservice.orders.integration.payment.dto.PaymentRequest;
import com.microservice.orders.integration.payment.dto.PaymentResponse;
import com.microservice.orders.order.dto.response.OrderResponse;
import com.microservice.orders.order.entity.Order;
import com.microservice.orders.order.entity.OrderItem;
import com.microservice.orders.order.entity.OrderStatus;
import com.microservice.orders.order.entity.PaymentMethod;
import com.microservice.orders.order.entity.PaymentStatus;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Finishes an order that an earlier attempt left part-way, when the client retries with the same
 * idempotency key.
 *
 * <p>The order ID is derived from the key, so the retry finds the saved order and continues from
 * the state it reached: it repeats each remaining step with the same idempotency keys, so steps
 * that did succeed last time are not done twice.
 */
@Component
class OrderRecovery {

    private static final String CONTEXT = " during recovery";

    private final OrderTransactions transactions;
    private final InventoryCoordinator inventory;
    private final PaymentCoordinator payment;

    OrderRecovery(OrderTransactions transactions, InventoryCoordinator inventory, PaymentCoordinator payment) {
        this.transactions = transactions;
        this.inventory = inventory;
        this.payment = payment;
    }

    OrderResponse recover(Order existingOrder, UUID userId) {
        UUID orderId = existingOrder.getOrderId();
        OrderStatus status = existingOrder.getStatus();
        if (status == OrderStatus.CANCELLED || status == OrderStatus.CONFIRMED) {
            return transactions.toResponse(existingOrder);
        }
        if (status != OrderStatus.PLACED) {
            throw new DownstreamServiceException(
                    "Order " + orderId + " is in an unrecoverable orchestration state: " + status);
        }

        List<UUID> reservationIds = existingOrder.getItems().stream()
                .map(OrderItem::getInventoryReservationId)
                .filter(Objects::nonNull)
                .toList();

        if (existingOrder.getPaymentMethod() == PaymentMethod.COD
                || existingOrder.getPaymentStatus() == PaymentStatus.NOT_REQUIRED) {
            inventory.commitIds(reservationIds);
            return transactions.markOrderConfirmed(orderId, userId);
        }

        switch (existingOrder.getPaymentStatus()) {
            case PENDING -> {
                // The authorization outcome was unknown last time: ask again with the same key.
                PaymentResponse authorization = payment.authorize(
                        new PaymentRequest(
                                orderId,
                                userId,
                                existingOrder.getPaymentMethod(),
                                existingOrder.getTotalAmount(),
                                existingOrder.getCurrency()),
                        CONTEXT);
                if ("FAILED".equals(authorization.status())) {
                    transactions.markPaymentFailedAndCancel(orderId, userId, authorization.failureMessage());
                    inventory.release(orderId, reservationIds);
                    return transactions.get(orderId, userId);
                }
                if (!"AUTHORIZED".equals(authorization.status())) {
                    throw new DownstreamServiceException(
                            "Payment Service returned unexpected recovery authorization status: "
                                    + authorization.status());
                }
                transactions.attachAuthorizedPayment(orderId, userId, authorization.paymentId());
                // continue to capture below
            }
            case AUTHORIZED -> {
                // continue to capture below
            }
            case CAPTURED, NOT_REQUIRED -> {
                inventory.commitIds(reservationIds);
                return transactions.markOrderConfirmed(orderId, userId);
            }
            case FAILED, VOIDED, REFUNDED -> {
                inventory.release(orderId, reservationIds);
                transactions.cancelAfterTerminalPayment(orderId, userId);
                return transactions.get(orderId, userId);
            }
        }

        PaymentResponse captured =
                payment.capture(transactions.requirePaymentId(orderId, userId), orderId, userId, CONTEXT);
        if (!"CAPTURED".equals(captured.status())) {
            throw new DownstreamServiceException(
                    "Payment Service returned unexpected recovery capture status: " + captured.status());
        }
        transactions.markPaymentCaptured(orderId, userId);
        try {
            inventory.commitIds(reservationIds);
        } catch (RuntimeException inventoryException) {
            payment.refundAfterInventoryFailure(orderId, userId, captured.paymentId());
            throw new DownstreamServiceException(
                    "Inventory could not be committed during order recovery. Order requires reconciliation.",
                    inventoryException);
        }
        return transactions.markOrderConfirmed(orderId, userId);
    }
}
