package com.microservice.orders.order.service;

import com.microservice.orders.exception.OrderNotFoundException;
import com.microservice.orders.order.dto.response.OrderPageResponse;
import com.microservice.orders.order.dto.response.OrderResponse;
import com.microservice.orders.order.dto.response.OrderSummaryResponse;
import com.microservice.orders.order.entity.Order;
import com.microservice.orders.order.entity.OrderItem;
import com.microservice.orders.order.entity.OrderStatus;
import com.microservice.orders.order.entity.PaymentMethod;
import com.microservice.orders.order.entity.PaymentStatus;
import com.microservice.orders.order.mapper.OrderMapper;
import com.microservice.orders.order.repository.OrderRepository;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Every database change the order flow makes, each in its own short transaction.
 *
 * <p>The order flow calls other services between these steps, so it never holds a database
 * transaction (or a row lock) open across a network call. State changes lock the order row
 * ({@code SELECT ... FOR UPDATE}) and go through the {@link Order} entity's own transition rules.
 */
@Component
class OrderTransactions {

    private final OrderRepository orderRepository;
    private final OrderMapper orderMapper;
    private final TransactionTemplate transactionTemplate;

    OrderTransactions(
            OrderRepository orderRepository,
            OrderMapper orderMapper,
            PlatformTransactionManager transactionManager) {
        this.orderRepository = orderRepository;
        this.orderMapper = orderMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    // ------------------------------------------------------------------ reads

    /** The order with its items, or {@code null} if this user has no order with this ID. */
    Order findWithItems(UUID orderId, UUID userId) {
        return transactionTemplate.execute(status ->
                orderRepository.findByOrderIdAndUserIdWithItems(orderId, userId).orElse(null));
    }

    OrderResponse toResponse(Order order) {
        return transactionTemplate.execute(status -> orderMapper.toResponse(order));
    }

    OrderResponse get(UUID orderId, UUID userId) {
        return transactionTemplate.execute(status -> {
            Order order = orderRepository.findByOrderIdAndUserId(orderId, userId)
                    .orElseThrow(() -> new OrderNotFoundException("Order not found: " + orderId));
            return orderMapper.toResponse(order);
        });
    }

    OrderPageResponse page(UUID userId, int page, int size) {
        return transactionTemplate.execute(status -> {
            Page<Order> result =
                    orderRepository.findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(page, size));
            List<OrderSummaryResponse> content =
                    result.getContent().stream().map(orderMapper::toSummaryResponse).toList();
            return new OrderPageResponse(
                    content,
                    result.getNumber(),
                    result.getSize(),
                    result.getTotalElements(),
                    result.getTotalPages(),
                    result.isFirst(),
                    result.isLast(),
                    result.isEmpty());
        });
    }

    UUID requirePaymentId(UUID orderId, UUID userId) {
        return transactionTemplate.execute(status -> orderRepository.findByOrderIdAndUserId(orderId, userId)
                .map(Order::getPaymentId)
                .orElseThrow(() -> new IllegalStateException("Order has no payment ID: " + orderId)));
    }

    // ------------------------------------------------------------------ order creation

    /** Saves a new order in PLACED state, with one item per reservation. */
    OrderResponse persistPlacedOrder(
            UUID orderId,
            UUID userId,
            PaymentMethod paymentMethod,
            List<ResolvedItem> resolvedItems,
            List<ReservationHandle> reservations) {
        return transactionTemplate.execute(status -> {
            Order order = Order.create(
                    orderId, userId, paymentMethod, resolvedItems.get(0).snapshot().currency());
            for (ReservationHandle reservation : reservations) {
                ResolvedItem item = reservation.item();
                order.addItem(
                        item.snapshot().productId(),
                        item.snapshot().productName(),
                        item.snapshot().unitPrice(),
                        item.snapshot().currency(),
                        item.request().quantity());
                OrderItem orderItem = order.getItems().get(order.getItems().size() - 1);
                orderItem.attachInventoryReservation(reservation.reservationId());
            }
            order.markPlaced();
            orderRepository.save(order);
            orderRepository.flush();
            return orderMapper.toResponse(order);
        });
    }

    void attachAuthorizedPayment(UUID orderId, UUID userId, UUID paymentId) {
        transactionTemplate.executeWithoutResult(status -> {
            Order order = lockOrder(orderId, userId);
            order.attachPayment(paymentId);
            order.markPaymentAuthorized();
            orderRepository.flush();
        });
    }

    void markPaymentCaptured(UUID orderId, UUID userId) {
        transactionTemplate.executeWithoutResult(status -> {
            lockOrder(orderId, userId).markPaymentCaptured();
            orderRepository.flush();
        });
    }

    void markPaymentFailedAndCancel(UUID orderId, UUID userId, String reason) {
        transactionTemplate.executeWithoutResult(status -> {
            Order order = lockOrder(orderId, userId);
            order.markPaymentFailed();
            order.cancel(reason);
            orderRepository.flush();
        });
    }

    OrderResponse markOrderConfirmed(UUID orderId, UUID userId) {
        return transactionTemplate.execute(status -> {
            Order order = lockOrder(orderId, userId);
            order.confirm();
            orderRepository.flush();
            return orderMapper.toResponse(order);
        });
    }

    /** After a successful refund: records it, if the order still shows the payment as captured. */
    void markRefundedIfCaptured(UUID orderId, UUID userId) {
        transactionTemplate.executeWithoutResult(status -> {
            Order order = orderRepository.findByOrderIdAndUserIdForUpdate(orderId, userId).orElse(null);
            if (order == null) {
                return;
            }
            if (order.getPaymentStatus() == PaymentStatus.CAPTURED) {
                order.markPaymentRefunded();
                orderRepository.flush();
            }
        });
    }

    /** Recovery: the payment already ended FAILED, VOIDED or REFUNDED, so the order is cancelled. */
    void cancelAfterTerminalPayment(UUID orderId, UUID userId) {
        transactionTemplate.executeWithoutResult(status -> {
            Order order = lockOrder(orderId, userId);
            if (order.getStatus() != OrderStatus.CANCELLED) {
                order.cancel("Recovered after terminal payment state " + order.getPaymentStatus());
                orderRepository.flush();
            }
        });
    }

    // ------------------------------------------------------------------ cancellation

    /** Locks the order, checks it may be cancelled, and returns what must be undone. */
    CancellationPlan planCancellation(UUID orderId, UUID userId, String reason, Consumer<Order> validator) {
        return transactionTemplate.execute(status -> {
            Order order = lockOrder(orderId, userId);
            validator.accept(order);
            List<UUID> reservationIds = order.getItems().stream()
                    .map(OrderItem::getInventoryReservationId)
                    .filter(Objects::nonNull)
                    .toList();
            return new CancellationPlan(
                    order.getOrderId(), order.getPaymentId(), order.getPaymentStatus(), reason, reservationIds);
        });
    }

    /** Records the cancellation once the payment and stock have been undone. */
    OrderResponse finishCancellation(UUID orderId, UUID userId, PaymentStatus plannedPaymentStatus, String reason) {
        return transactionTemplate.execute(status -> {
            Order order = lockOrder(orderId, userId);
            if (order.getStatus() == OrderStatus.CANCELLED) {
                return orderMapper.toResponse(order);
            }
            if (plannedPaymentStatus == PaymentStatus.AUTHORIZED) {
                order.markPaymentVoided();
            } else if (plannedPaymentStatus == PaymentStatus.CAPTURED) {
                order.markPaymentRefunded();
            }
            order.cancel(reason);
            orderRepository.flush();
            return orderMapper.toResponse(order);
        });
    }

    private Order lockOrder(UUID orderId, UUID userId) {
        return orderRepository.findByOrderIdAndUserIdForUpdate(orderId, userId)
                .orElseThrow(() -> new OrderNotFoundException("Order not found: " + orderId));
    }
}
