package com.microservice.orders.order.service;

import com.microservice.orders.exception.DownstreamServiceException;
import com.microservice.orders.exception.InventoryReservationException;
import com.microservice.orders.inventory.InventoryClient;
import com.microservice.orders.inventory.dto.response.InventoryOperationResponse;
import com.microservice.orders.inventory.dto.response.ReservationResponse;
import com.microservice.orders.order.dto.request.OrderItemRequest;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Stock reservations for an order: reserve, commit, release.
 *
 * <p>Every reservation uses an idempotency key derived from the order and product, so a retried
 * request reserves the same stock again instead of reserving it twice.
 */
@Component
class InventoryCoordinator {

    private static final Logger log = LoggerFactory.getLogger(InventoryCoordinator.class);

    private final InventoryClient inventoryClient;

    InventoryCoordinator(InventoryClient inventoryClient) {
        this.inventoryClient = inventoryClient;
    }

    static List<UUID> reservationIds(List<ReservationHandle> reservations) {
        return reservations.stream().map(ReservationHandle::reservationId).toList();
    }

    ReservationHandle reserve(UUID orderId, ResolvedItem item) {
        UUID productId = item.request().productId();
        ReservationResponse reservation = inventoryClient.reserve(
                orderId, productId, item.request().quantity(), "order:" + orderId + ":product:" + productId);
        validateReservation(reservation, orderId, item.request());
        return new ReservationHandle(reservation.reservationId(), item);
    }

    void commit(List<ReservationHandle> reservations) {
        commitIds(reservationIds(reservations));
    }

    void commitIds(List<UUID> reservationIds) {
        for (UUID reservationId : reservationIds) {
            InventoryOperationResponse response = inventoryClient.commit(reservationId);
            if (response == null) {
                throw new InventoryReservationException("Inventory Service returned an empty commit response");
            }
            if (!"COMMITTED".equals(response.status())) {
                throw new InventoryReservationException("Inventory reservation " + reservationId
                        + " was not committed. Status: " + response.status());
            }
        }
    }

    /**
     * Releases every reservation, continuing past failures so one bad release does not leave the
     * others held. Throws a single {@link DownstreamServiceException} at the end if any failed.
     */
    void release(UUID orderId, List<UUID> reservationIds) {
        RuntimeException firstFailure = null;
        for (UUID reservationId : reservationIds) {
            try {
                InventoryOperationResponse response = inventoryClient.release(reservationId);
                if (response == null) {
                    throw new DownstreamServiceException("Inventory Service returned an empty release response");
                }
                if (!"RELEASED".equals(response.status()) && !"EXPIRED".equals(response.status())) {
                    throw new InventoryReservationException("Reservation " + reservationId
                            + " could not be released. Status: " + response.status());
                }
                log.info("Released inventory reservation {} for cancelled order {}", reservationId, orderId);
            } catch (RuntimeException exception) {
                if (firstFailure == null) {
                    firstFailure = exception;
                } else {
                    firstFailure.addSuppressed(exception);
                }
                log.error("Failed to release inventory reservation {} for cancelled order {}",
                        reservationId, orderId, exception);
            }
        }
        if (firstFailure != null) {
            throw new DownstreamServiceException(
                    "Unable to release one or more inventory reservations for order " + orderId, firstFailure);
        }
    }

    /**
     * Undoes the reservations made so far after a failure whose outcome is known. A failure of the
     * undo itself is attached to the original exception rather than hiding it.
     */
    void compensate(UUID orderId, List<ReservationHandle> reservations, RuntimeException originalException) {
        if (reservations.isEmpty()) {
            return;
        }
        try {
            release(orderId, reservationIds(reservations));
        } catch (RuntimeException compensationException) {
            originalException.addSuppressed(compensationException);
            log.error("Inventory compensation failed", compensationException);
        }
    }

    private static void validateReservation(ReservationResponse reservation, UUID orderId, OrderItemRequest request) {
        if (reservation == null) {
            throw new DownstreamServiceException("Inventory Service returned no reservation");
        }
        if (!orderId.equals(reservation.orderId())) {
            throw new InventoryReservationException("Inventory reservation returned the wrong order ID");
        }
        if (!request.productId().equals(reservation.productId())) {
            throw new InventoryReservationException("Inventory reservation returned the wrong product ID");
        }
        if (!Integer.valueOf(request.quantity()).equals(reservation.quantity())) {
            throw new InventoryReservationException("Inventory reservation returned the wrong quantity");
        }
        if (!"RESERVED".equals(reservation.status())) {
            throw new InventoryReservationException("Inventory reservation was not created in RESERVED state");
        }
    }
}
