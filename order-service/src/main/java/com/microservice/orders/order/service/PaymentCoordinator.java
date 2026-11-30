package com.microservice.orders.order.service;

import com.microservice.orders.exception.DownstreamServiceException;
import com.microservice.orders.integration.payment.PaymentClient;
import com.microservice.orders.integration.payment.dto.PaymentRequest;
import com.microservice.orders.integration.payment.dto.PaymentResponse;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Calls to the payment service: authorize, capture, refund, void.
 *
 * <p>Each call uses an idempotency key derived from the order and the operation, so a retry reaches
 * the same payment instead of charging twice. A {@link DownstreamServiceException} (timeout,
 * unreachable service) means the outcome is <em>unknown</em>: it is logged and passed on unchanged,
 * and callers must not compensate for it.
 */
@Component
class PaymentCoordinator {

    private static final Logger log = LoggerFactory.getLogger(PaymentCoordinator.class);

    private final PaymentClient paymentClient;
    private final OrderTransactions transactions;

    PaymentCoordinator(PaymentClient paymentClient, OrderTransactions transactions) {
        this.paymentClient = paymentClient;
        this.transactions = transactions;
    }

    static String idempotencyKey(UUID orderId, String operation) {
        return "order:" + orderId + ":payment:" + operation;
    }

    /**
     * @param context added to the log message, e.g. {@code " during recovery"}
     */
    PaymentResponse authorize(PaymentRequest request, String context) {
        UUID orderId = request.orderId();
        PaymentResponse response;
        try {
            response = paymentClient.authorize(request, idempotencyKey(orderId, "authorize"));
        } catch (DownstreamServiceException exception) {
            log.error("Unknown payment authorization outcome" + context + " for order {}", orderId, exception);
            throw exception;
        }
        validate(response, orderId, request.userId());
        return response;
    }

    PaymentResponse capture(UUID paymentId, UUID orderId, UUID userId, String context) {
        PaymentResponse response;
        try {
            response = paymentClient.capture(paymentId, idempotencyKey(orderId, "capture"));
        } catch (DownstreamServiceException exception) {
            log.error("Unknown payment capture outcome" + context + " for order {}", orderId, exception);
            throw exception;
        }
        validate(response, orderId, userId);
        return response;
    }

    /**
     * Money was captured but the stock could not be committed: try to give the money back. This
     * never throws, because the caller is already failing the order for reconciliation; a refund
     * that fails or is unknown is logged as CRITICAL instead.
     */
    void refundAfterInventoryFailure(UUID orderId, UUID userId, UUID paymentId) {
        try {
            PaymentResponse refund =
                    paymentClient.refund(paymentId, idempotencyKey(orderId, "refund-after-inventory-failure"));
            if (!"REFUNDED".equals(refund.status())) {
                log.error("Refund did not reach REFUNDED for order {}. Payment status={}", orderId, refund.status());
                return;
            }
            transactions.markRefundedIfCaptured(orderId, userId);
        } catch (RuntimeException exception) {
            log.error("CRITICAL: refund failed/unknown after inventory commit failure for order {}. "
                    + "Manual/reconciliation processing required.", orderId, exception);
        }
    }

    /** Cancellation of an authorized (not yet captured) payment. */
    void voidForCancellation(UUID orderId, UUID paymentId) {
        try {
            PaymentResponse response = paymentClient.voidPayment(paymentId, idempotencyKey(orderId, "void"));
            if (!"VOIDED".equals(response.status())) {
                throw new DownstreamServiceException(
                        "Payment Service did not void payment. Current status: " + response.status());
            }
        } catch (RuntimeException exception) {
            throw new DownstreamServiceException("Unable to safely void payment for order " + orderId, exception);
        }
    }

    /** Cancellation of a captured payment. */
    void refundForCancellation(UUID orderId, UUID paymentId) {
        try {
            PaymentResponse response = paymentClient.refund(paymentId, idempotencyKey(orderId, "refund"));
            if (!"REFUNDED".equals(response.status())) {
                throw new DownstreamServiceException(
                        "Payment Service did not refund payment. Current status: " + response.status());
            }
        } catch (RuntimeException exception) {
            throw new DownstreamServiceException("Unable to safely refund payment for order " + orderId, exception);
        }
    }

    private static void validate(PaymentResponse response, UUID orderId, UUID userId) {
        if (response == null) {
            throw new DownstreamServiceException("Payment Service returned an empty response");
        }
        if (!orderId.equals(response.orderId())) {
            throw new DownstreamServiceException("Payment Service returned a payment for another order");
        }
        if (!userId.equals(response.userId())) {
            throw new DownstreamServiceException("Payment Service returned a payment for another user");
        }
        if (response.paymentId() == null) {
            throw new DownstreamServiceException("Payment Service returned no payment ID");
        }
    }
}
