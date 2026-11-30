package com.microservice.orders.order.service;

import com.microservice.orders.config.properties.OrderProperties;
import com.microservice.orders.exception.DownstreamServiceException;
import com.microservice.orders.exception.EmptyOrderException;
import com.microservice.orders.exception.InvalidOrderStateException;
import com.microservice.orders.exception.PaymentFailedException;
import com.microservice.orders.idempotency.service.IdempotencyResult;
import com.microservice.orders.idempotency.service.IdempotencyService;
import com.microservice.orders.idempotency.service.RequestHashService;
import com.microservice.orders.integration.payment.dto.PaymentRequest;
import com.microservice.orders.integration.payment.dto.PaymentResponse;
import com.microservice.orders.order.dto.request.CancelOrderRequest;
import com.microservice.orders.order.dto.request.CreateOrderRequest;
import com.microservice.orders.order.dto.response.OrderPageResponse;
import com.microservice.orders.order.dto.response.OrderResponse;
import com.microservice.orders.order.entity.Order;
import com.microservice.orders.order.entity.OrderStatus;
import com.microservice.orders.order.entity.PaymentMethod;
import com.microservice.orders.order.entity.PaymentStatus;
import com.microservice.orders.security.CurrentUser;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Places, reads and cancels orders.
 *
 * <p>Placing an order is a sequence of calls to other services: reserve stock, save the order,
 * authorize the payment, capture it, commit the stock. This class owns that sequence and the
 * decision taken at each outcome; the mechanics live in {@link InventoryCoordinator},
 * {@link PaymentCoordinator}, {@link OrderTransactions} and {@link OrderRecovery}.
 *
 * <p>The rule that shapes every decision: a <em>known</em> failure is undone, an <em>unknown</em>
 * outcome ({@link DownstreamServiceException}: a timeout or an unreachable service) is not. After a
 * payment timeout the customer may have been charged, so releasing the stock could sell goods that
 * were paid for; the order is left as it is for a retry or for reconciliation.
 */
@Service
public class OrderServiceImpl implements OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderServiceImpl.class);
    private static final int MAX_PAGE_SIZE = 100;

    private final CurrentUser currentUser;
    private final OrderItemResolver itemResolver;
    private final InventoryCoordinator inventory;
    private final PaymentCoordinator payment;
    private final OrderTransactions transactions;
    private final OrderRecovery recovery;
    private final IdempotencyService idempotencyService;
    private final RequestHashService requestHashService;
    private final OrderProperties orderProperties;
    private final ObjectMapper objectMapper;

    public OrderServiceImpl(
            CurrentUser currentUser,
            OrderItemResolver itemResolver,
            InventoryCoordinator inventory,
            PaymentCoordinator payment,
            OrderTransactions transactions,
            OrderRecovery recovery,
            IdempotencyService idempotencyService,
            RequestHashService requestHashService,
            OrderProperties orderProperties,
            ObjectMapper objectMapper) {
        this.currentUser = currentUser;
        this.itemResolver = itemResolver;
        this.inventory = inventory;
        this.payment = payment;
        this.transactions = transactions;
        this.recovery = recovery;
        this.idempotencyService = idempotencyService;
        this.requestHashService = requestHashService;
        this.orderProperties = orderProperties;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------ create

    @Override
    public OrderResponse createOrder(CreateOrderRequest request, String idempotencyKey) {
        validateRequest(request);
        UUID userId = currentUser.userId();
        String key = validateIdempotencyKey(idempotencyKey);
        String requestHash = requestHashService.hash(request);

        // 1. Same key already completed: return the stored response, do nothing else.
        IdempotencyResult idempotency = idempotencyService.begin(userId, key, requestHash);
        if (!idempotency.shouldProcess()) {
            return deserializeOrderResponse(idempotency.responseBody());
        }

        // 2. Same key, earlier attempt stopped part-way: the derived order ID finds it; resume it.
        UUID orderId = deterministicOrderId(userId, key);
        Order existingOrder = transactions.findWithItems(orderId, userId);
        if (existingOrder != null) {
            OrderResponse response = recovery.recover(existingOrder, userId);
            completeIdempotency(userId, key, requestHash, response);
            return response;
        }

        // 3. New order.
        List<ResolvedItem> items = itemResolver.resolve(request);
        List<ReservationHandle> reservations = new ArrayList<>(items.size());
        try {
            for (ResolvedItem item : items) {
                reservations.add(inventory.reserve(orderId, item));
            }
            OrderResponse placed =
                    transactions.persistPlacedOrder(orderId, userId, request.paymentMethod(), items, reservations);
            OrderResponse confirmed = request.paymentMethod() == PaymentMethod.COD
                    ? confirmCashOnDelivery(orderId, userId, reservations)
                    : payAndConfirm(orderId, userId, request.paymentMethod(), placed, reservations);
            completeIdempotency(userId, key, requestHash, confirmed);
            return confirmed;
        } catch (PaymentFailedException exception) {
            throw exception; // already cancelled and released
        } catch (RuntimeException exception) {
            if (!(exception instanceof DownstreamServiceException)) {
                inventory.compensate(orderId, reservations, exception); // known failure: undo
            }
            throw exception; // unknown outcome: leave as is for a retry or reconciliation
        }
    }

    private OrderResponse confirmCashOnDelivery(UUID orderId, UUID userId, List<ReservationHandle> reservations) {
        inventory.commit(reservations);
        return transactions.markOrderConfirmed(orderId, userId);
    }

    private OrderResponse payAndConfirm(
            UUID orderId,
            UUID userId,
            PaymentMethod paymentMethod,
            OrderResponse placed,
            List<ReservationHandle> reservations) {
        // Authorize. Amount and currency come from the saved order, which priced the items itself.
        PaymentResponse authorization = payment.authorize(
                new PaymentRequest(orderId, userId, paymentMethod, placed.totalAmount(), placed.currency()), "");
        if ("FAILED".equals(authorization.status())) {
            // Known decline: cancel the order and give the stock back.
            transactions.markPaymentFailedAndCancel(orderId, userId, authorization.failureMessage());
            inventory.release(orderId, InventoryCoordinator.reservationIds(reservations));
            throw new PaymentFailedException(
                    authorization.failureMessage() == null
                            ? "Payment authorization failed"
                            : authorization.failureMessage(),
                    authorization.failureCode());
        }
        if (!"AUTHORIZED".equals(authorization.status())) {
            throw new DownstreamServiceException(
                    "Payment Service returned unexpected authorization status: " + authorization.status());
        }
        transactions.attachAuthorizedPayment(orderId, userId, authorization.paymentId());

        // Capture.
        PaymentResponse captured = payment.capture(authorization.paymentId(), orderId, userId, "");
        if (!"CAPTURED".equals(captured.status())) {
            throw new DownstreamServiceException(
                    "Payment Service returned unexpected capture status: " + captured.status());
        }
        transactions.markPaymentCaptured(orderId, userId);

        // Commit the stock. If that fails after the money moved, refund and flag for reconciliation.
        try {
            inventory.commit(reservations);
        } catch (RuntimeException inventoryException) {
            log.error("Inventory commit failed after payment capture for order {}", orderId, inventoryException);
            payment.refundAfterInventoryFailure(orderId, userId, authorization.paymentId());
            throw new DownstreamServiceException(
                    "Inventory could not be committed after payment capture. Order requires reconciliation.",
                    inventoryException);
        }
        return transactions.markOrderConfirmed(orderId, userId);
    }

    // ------------------------------------------------------------------ read

    @Override
    public OrderResponse getOrder(UUID orderId) {
        if (orderId == null) {
            throw new IllegalArgumentException("Order ID must not be null");
        }
        return transactions.get(orderId, currentUser.userId());
    }

    @Override
    public OrderPageResponse getOrders(int page, int size) {
        if (page < 0) {
            throw new IllegalArgumentException("Page must not be negative");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("Page size must be between 1 and " + MAX_PAGE_SIZE);
        }
        return transactions.page(currentUser.userId(), page, size);
    }

    // ------------------------------------------------------------------ cancel

    @Override
    public OrderResponse cancelOrder(UUID orderId, CancelOrderRequest request) {
        if (orderId == null) {
            throw new IllegalArgumentException("Order ID must not be null");
        }
        UUID userId = currentUser.userId();
        String reason = request == null ? null : request.reason();

        CancellationPlan plan =
                transactions.planCancellation(orderId, userId, reason, OrderServiceImpl::validateCancellation);
        if (plan == null) {
            throw new IllegalStateException("Cancellation plan could not be created");
        }
        // Undo the payment first: if that fails, the stock is still held and the order unchanged.
        if (plan.paymentId() != null) {
            if (plan.paymentStatus() == PaymentStatus.AUTHORIZED) {
                payment.voidForCancellation(orderId, plan.paymentId());
            } else if (plan.paymentStatus() == PaymentStatus.CAPTURED) {
                payment.refundForCancellation(orderId, plan.paymentId());
            }
        }
        inventory.release(orderId, plan.reservationIds());
        return transactions.finishCancellation(orderId, userId, plan.paymentStatus(), reason);
    }

    private static void validateCancellation(Order order) {
        if (order.getStatus() == OrderStatus.CANCELLED) {
            throw new IllegalStateException("Order is already cancelled");
        }
        if (order.getStatus() != OrderStatus.PLACED) {
            throw new IllegalStateException("Only PLACED orders can currently be cancelled");
        }
        PaymentStatus paymentStatus = order.getPaymentStatus();
        if (paymentStatus == PaymentStatus.PENDING) {
            throw new InvalidOrderStateException("Online payment authorization outcome is unresolved; "
                    + "order must be reconciled before cancellation");
        }
        if (paymentStatus == PaymentStatus.NOT_REQUIRED) {
            return;
        }
        if (paymentStatus == PaymentStatus.AUTHORIZED || paymentStatus == PaymentStatus.CAPTURED) {
            if (order.getPaymentId() == null) {
                throw new IllegalStateException("Payment ID is required for payment compensation");
            }
            return;
        }
        if (paymentStatus == PaymentStatus.FAILED
                || paymentStatus == PaymentStatus.VOIDED
                || paymentStatus == PaymentStatus.REFUNDED) {
            return;
        }
        throw new IllegalStateException("Unsupported payment state for cancellation: " + paymentStatus);
    }

    // ------------------------------------------------------------------ validation and idempotency

    private static void validateRequest(CreateOrderRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Order request must not be null");
        }
        if (request.items() == null || request.items().isEmpty()) {
            throw new EmptyOrderException("Order must contain at least one item");
        }
        if (request.paymentMethod() == null) {
            throw new IllegalArgumentException("Payment method is required");
        }
    }

    private String validateIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key is required");
        }
        String normalized = idempotencyKey.trim();
        if (normalized.length() > orderProperties.idempotencyKeyMaxLength()) {
            throw new IllegalArgumentException(
                    "Idempotency-Key must not exceed " + orderProperties.idempotencyKeyMaxLength() + " characters");
        }
        return normalized;
    }

    /** The same user and key always give the same order ID, which is what makes a retry find its order. */
    private static UUID deterministicOrderId(UUID userId, String idempotencyKey) {
        String material = "order:" + userId + ":" + idempotencyKey;
        return UUID.nameUUIDFromBytes(material.getBytes(StandardCharsets.UTF_8));
    }

    private void completeIdempotency(UUID userId, String key, String requestHash, OrderResponse response) {
        try {
            idempotencyService.complete(userId, key, requestHash, 201, objectMapper.writeValueAsString(response));
        } catch (JacksonException exception) {
            throw new IllegalStateException("Unable to serialize order response", exception);
        }
    }

    private OrderResponse deserializeOrderResponse(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            throw new IllegalStateException("Stored order response is empty");
        }
        try {
            return objectMapper.readValue(responseBody, OrderResponse.class);
        } catch (JacksonException exception) {
            throw new IllegalStateException("Unable to deserialize stored order response", exception);
        }
    }
}
