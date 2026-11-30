package com.microservice.orders.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.microservice.orders.config.properties.OrderProperties;
import com.microservice.orders.exception.DownstreamServiceException;
import com.microservice.orders.exception.PaymentFailedException;
import com.microservice.orders.idempotency.service.IdempotencyResult;
import com.microservice.orders.idempotency.service.IdempotencyService;
import com.microservice.orders.idempotency.service.RequestHashService;
import com.microservice.orders.integration.payment.PaymentClient;
import com.microservice.orders.integration.payment.dto.PaymentRequest;
import com.microservice.orders.integration.payment.dto.PaymentResponse;
import com.microservice.orders.integration.product.ProductClient;
import com.microservice.orders.integration.product.dto.ProductSnapshot;
import com.microservice.orders.inventory.InventoryClient;
import com.microservice.orders.inventory.dto.response.InventoryOperationResponse;
import com.microservice.orders.inventory.dto.response.ReservationResponse;
import com.microservice.orders.order.dto.request.CreateOrderRequest;
import com.microservice.orders.order.dto.request.OrderItemRequest;
import com.microservice.orders.order.dto.response.OrderResponse;
import com.microservice.orders.order.entity.Order;
import com.microservice.orders.order.entity.OrderStatus;
import com.microservice.orders.order.entity.PaymentMethod;
import com.microservice.orders.order.entity.PaymentStatus;
import com.microservice.orders.order.mapper.OrderMapper;
import com.microservice.orders.order.repository.OrderRepository;
import com.microservice.orders.security.CurrentUser;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Unit tests for the order-creation saga in {@link OrderServiceImpl#createOrder}.
 *
 * <p>The remote services (product, inventory, payment) and the idempotency store are mocked. The
 * domain model ({@link Order}), the mapper, the JSON mapper and the request hashing are real, and the
 * repository is backed by an in-memory map, so every state transition the service makes goes through
 * the real entity rules (e.g. {@code markPaymentCaptured} requires AUTHORIZED).
 *
 * <p>Each test pins one payment/inventory outcome and asserts the three things that matter for it:
 * the final order state, which compensations ran (and which must NOT have run), and whether the
 * idempotency key was completed.
 */
class OrderServiceImplTest {

    private static final UUID USER_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID PRODUCT_A = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");
    private static final UUID PRODUCT_B = UUID.fromString("bbbbbbbb-0000-0000-0000-000000000002");
    private static final UUID PAYMENT_ID = UUID.fromString("99999999-0000-0000-0000-000000000009");
    private static final BigDecimal PRICE_A = new BigDecimal("499.50");
    private static final BigDecimal PRICE_B = new BigDecimal("120.00");
    private static final String KEY = "checkout-7f3c";

    private ProductClient productClient;
    private InventoryClient inventoryClient;
    private PaymentClient paymentClient;
    private IdempotencyService idempotencyService;
    private ObjectMapper objectMapper;

    /** In-memory stand-in for the orders table. */
    private Map<UUID, Order> ordersTable;

    private OrderServiceImpl service;

    @BeforeEach
    void setUp() {
        CurrentUser currentUser = mock(CurrentUser.class);
        when(currentUser.userId()).thenReturn(USER_ID);

        productClient = mock(ProductClient.class);
        when(productClient.getProductSnapshot(PRODUCT_A))
                .thenReturn(new ProductSnapshot(PRODUCT_A, "Mechanical keyboard", PRICE_A, "INR"));
        when(productClient.getProductSnapshot(PRODUCT_B))
                .thenReturn(new ProductSnapshot(PRODUCT_B, "Mouse pad", PRICE_B, "INR"));

        inventoryClient = mock(InventoryClient.class);
        when(inventoryClient.reserve(any(), any(), anyInt(), anyString()))
                .thenAnswer(inv -> reserved(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2)));
        when(inventoryClient.commit(any()))
                .thenAnswer(inv -> inventoryOp(inv.getArgument(0), "COMMITTED"));
        when(inventoryClient.release(any()))
                .thenAnswer(inv -> inventoryOp(inv.getArgument(0), "RELEASED"));

        paymentClient = mock(PaymentClient.class);

        idempotencyService = mock(IdempotencyService.class);
        when(idempotencyService.begin(any(), anyString(), anyString()))
                .thenReturn(IdempotencyResult.process());

        ordersTable = new HashMap<>();
        OrderRepository orderRepository = mock(OrderRepository.class);
        when(orderRepository.save(any(Order.class))).thenAnswer(inv -> {
            Order order = inv.getArgument(0);
            ordersTable.put(order.getOrderId(), order);
            return order;
        });
        when(orderRepository.findByOrderIdAndUserIdWithItems(any(), any()))
                .thenAnswer(inv -> findOwned(inv.getArgument(0), inv.getArgument(1)));
        when(orderRepository.findByOrderIdAndUserIdForUpdate(any(), any()))
                .thenAnswer(inv -> findOwned(inv.getArgument(0), inv.getArgument(1)));
        when(orderRepository.findByOrderIdAndUserId(any(), any()))
                .thenAnswer(inv -> findOwned(inv.getArgument(0), inv.getArgument(1)));

        // TransactionTemplate only needs begin/commit to succeed; there is no database here.
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        objectMapper = JsonMapper.builder().build();

        // The real collaborators, wired as Spring wires them; only the remote clients,
        // the idempotency store and the repository are test doubles.
        OrderProperties orderProperties = new OrderProperties(50, 100, 128);
        OrderTransactions transactions =
                new OrderTransactions(orderRepository, new OrderMapper(), transactionManager);
        InventoryCoordinator inventory = new InventoryCoordinator(inventoryClient);
        PaymentCoordinator payment = new PaymentCoordinator(paymentClient, transactions);

        service = new OrderServiceImpl(
                currentUser,
                new OrderItemResolver(productClient, orderProperties),
                inventory,
                payment,
                transactions,
                new OrderRecovery(transactions, inventory, payment),
                idempotencyService,
                new RequestHashService(objectMapper),
                orderProperties,
                objectMapper);
    }

    // ------------------------------------------------------------------ happy paths

    @Test
    @DisplayName("COD: stock is reserved then committed, no payment call, order CONFIRMED")
    void cashOnDeliveryConfirmsWithoutPayment() {
        OrderResponse response = service.createOrder(request(PaymentMethod.COD, 2), KEY);

        assertThat(response.status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(response.paymentStatus()).isEqualTo(PaymentStatus.NOT_REQUIRED);
        assertThat(response.totalAmount()).isEqualByComparingTo("999.00");

        verify(inventoryClient).reserve(eq(response.orderId()), eq(PRODUCT_A), eq(2),
                eq("order:" + response.orderId() + ":product:" + PRODUCT_A));
        verify(inventoryClient).commit(any());
        verify(inventoryClient, never()).release(any());
        verifyNoInteractions(paymentClient);
        assertIdempotencyCompletedWith(response);
    }

    @Test
    @DisplayName("Online payment: authorize -> capture -> commit stock, order CONFIRMED and CAPTURED")
    void onlinePaymentHappyPath() {
        when(paymentClient.authorize(any(), anyString()))
                .thenAnswer(inv -> authorized(inv.getArgument(0)));
        when(paymentClient.capture(eq(PAYMENT_ID), anyString()))
                .thenAnswer(inv -> payment(storedOrderId(), "CAPTURED"));

        OrderResponse response = service.createOrder(twoItemCardRequest(), KEY);

        assertThat(response.status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(response.paymentStatus()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(response.paymentId()).isEqualTo(PAYMENT_ID);

        // The amount sent to the payment service is computed from the product snapshots,
        // never taken from the client: 2 x 499.50 + 1 x 120.00.
        ArgumentCaptor<PaymentRequest> paymentRequest = ArgumentCaptor.forClass(PaymentRequest.class);
        verify(paymentClient).authorize(paymentRequest.capture(),
                eq("order:" + response.orderId() + ":payment:authorize"));
        assertThat(paymentRequest.getValue().amount()).isEqualByComparingTo("1119.00");
        assertThat(paymentRequest.getValue().currency()).isEqualTo("INR");
        assertThat(paymentRequest.getValue().userId()).isEqualTo(USER_ID);

        verify(paymentClient).capture(PAYMENT_ID, "order:" + response.orderId() + ":payment:capture");
        verify(inventoryClient, times(2)).commit(any());
        verify(inventoryClient, never()).release(any());
        verify(paymentClient, never()).refund(any(), anyString());
        assertIdempotencyCompletedWith(response);
    }

    @Test
    @DisplayName("Replay: a completed key returns the stored response and calls nothing downstream")
    void completedIdempotencyKeyReplaysStoredResponse() {
        // First request succeeds and stores its response body.
        OrderResponse original = service.createOrder(request(PaymentMethod.COD, 1), KEY);
        ArgumentCaptor<String> storedBody = ArgumentCaptor.forClass(String.class);
        verify(idempotencyService).complete(eq(USER_ID), eq(KEY), anyString(), eq(201), storedBody.capture());

        // Second request with the same key: the idempotency store says "replay".
        when(idempotencyService.begin(any(), anyString(), anyString()))
                .thenReturn(IdempotencyResult.replay(201, storedBody.getValue()));

        OrderResponse replayed = service.createOrder(request(PaymentMethod.COD, 1), KEY);

        assertThat(replayed).isEqualTo(original);
        verify(inventoryClient, times(1)).reserve(any(), any(), anyInt(), anyString());
        verify(productClient, times(1)).getProductSnapshot(any());
        verifyNoInteractions(paymentClient);
    }

    // ------------------------------------------------------------------ known failure

    @Test
    @DisplayName("Payment declined: order CANCELLED, payment FAILED, reserved stock released")
    void declinedPaymentCancelsOrderAndReleasesStock() {
        when(paymentClient.authorize(any(), anyString()))
                .thenAnswer(inv -> declined(inv.getArgument(0)));

        assertThatThrownBy(() -> service.createOrder(twoItemCardRequest(), KEY))
                .isInstanceOf(PaymentFailedException.class)
                .hasMessage("Card declined by issuer")
                .extracting(e -> ((PaymentFailedException) e).getFailureCode())
                .isEqualTo("CARD_DECLINED");

        Order order = storedOrder();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(order.getPaymentStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(order.getCancellationReason()).isEqualTo("Card declined by issuer");

        verify(inventoryClient, times(2)).release(any());
        verify(inventoryClient, never()).commit(any());
        verify(paymentClient, never()).capture(any(), anyString());
        verify(idempotencyService, never()).complete(any(), any(), any(), anyInt(), any());
    }

    @Test
    @DisplayName("Reservation rejected for the 2nd item: the 1st item's reservation is released, no order saved")
    void failedReservationCompensatesEarlierReservations() {
        when(inventoryClient.reserve(any(), eq(PRODUCT_B), anyInt(), anyString()))
                .thenAnswer(inv -> new ReservationResponse(UUID.randomUUID(), inv.getArgument(0), PRODUCT_B,
                        inv.getArgument(2), "REJECTED", Instant.now(), Instant.now(), Instant.now()));

        assertThatThrownBy(() -> service.createOrder(twoItemCardRequest(), KEY))
                .hasMessageContaining("RESERVED");

        verify(inventoryClient, times(1)).release(any()); // only PRODUCT_A had been reserved
        assertThat(ordersTable).isEmpty();
        verifyNoInteractions(paymentClient);
    }

    // ------------------------------------------------------------------ unknown outcomes

    @Test
    @DisplayName("Authorization timeout: outcome unknown, so nothing is cancelled or released")
    void authorizationTimeoutLeavesOrderForReconciliation() {
        when(paymentClient.authorize(any(), anyString()))
                .thenThrow(new DownstreamServiceException("Payment Service timed out"));

        assertThatThrownBy(() -> service.createOrder(twoItemCardRequest(), KEY))
                .isInstanceOf(DownstreamServiceException.class)
                .hasMessage("Payment Service timed out");

        // The customer may already have been charged: releasing stock or cancelling here
        // could sell goods we no longer hold. The order stays PLACED / PENDING.
        Order order = storedOrder();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PLACED);
        assertThat(order.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        verify(inventoryClient, never()).release(any());
        verify(inventoryClient, never()).commit(any());
        verify(idempotencyService, never()).complete(any(), any(), any(), anyInt(), any());
    }

    @Test
    @DisplayName("Retry after authorization timeout: same key resumes the saved order, no second reservation")
    void retryAfterAuthorizationTimeoutRecoversSameOrder() {
        when(paymentClient.authorize(any(), anyString()))
                .thenThrow(new DownstreamServiceException("Payment Service timed out"))
                .thenAnswer(inv -> authorized(inv.getArgument(0)));
        when(paymentClient.capture(eq(PAYMENT_ID), anyString()))
                .thenAnswer(inv -> payment(storedOrderId(), "CAPTURED"));

        assertThatThrownBy(() -> service.createOrder(twoItemCardRequest(), KEY))
                .isInstanceOf(DownstreamServiceException.class);
        UUID firstOrderId = storedOrderId();

        OrderResponse retried = service.createOrder(twoItemCardRequest(), KEY);

        assertThat(retried.orderId()).isEqualTo(firstOrderId); // deterministic order ID from the key
        assertThat(retried.status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(retried.paymentStatus()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(ordersTable).hasSize(1);

        // Both authorize attempts used the same payment idempotency key, so the payment
        // service can deduplicate if the first one actually went through.
        verify(paymentClient, times(2))
                .authorize(any(), eq("order:" + firstOrderId + ":payment:authorize"));
        verify(inventoryClient, times(2)).reserve(any(), any(), anyInt(), anyString()); // first attempt only
        verify(inventoryClient, times(2)).commit(any());
        verify(idempotencyService).complete(eq(USER_ID), eq(KEY), anyString(), eq(201), anyString());
    }

    @Test
    @DisplayName("Retry after the reservations expired: payment captured then refunded, order flagged")
    void retryAfterReservationsExpiredRefundsAndFlagsReconciliation() {
        // What TimeoutOrderingTest prevents: the retry arrives after product-service has
        // already returned the stock of the abandoned reservations.
        when(paymentClient.authorize(any(), anyString()))
                .thenThrow(new DownstreamServiceException("Payment Service timed out"))
                .thenAnswer(inv -> authorized(inv.getArgument(0)));
        when(paymentClient.capture(eq(PAYMENT_ID), anyString()))
                .thenAnswer(inv -> payment(storedOrderId(), "CAPTURED"));
        when(paymentClient.refund(eq(PAYMENT_ID), anyString()))
                .thenAnswer(inv -> payment(storedOrderId(), "REFUNDED"));
        assertThatThrownBy(() -> service.createOrder(twoItemCardRequest(), KEY))
                .isInstanceOf(DownstreamServiceException.class);
        UUID orderId = storedOrderId();

        when(inventoryClient.commit(any()))
                .thenAnswer(inv -> inventoryOp(inv.getArgument(0), "EXPIRED"));

        assertThatThrownBy(() -> service.createOrder(twoItemCardRequest(), KEY))
                .isInstanceOf(DownstreamServiceException.class)
                .hasMessageContaining("during order recovery")
                .hasMessageContaining("requires reconciliation");

        verify(paymentClient).refund(PAYMENT_ID,
                "order:" + orderId + ":payment:refund-after-inventory-failure");
        Order order = storedOrder();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PLACED);
        assertThat(order.getPaymentStatus()).isEqualTo(PaymentStatus.REFUNDED);
        verify(inventoryClient, never()).release(any());
        verify(idempotencyService, never()).complete(any(), any(), any(), anyInt(), any());
    }

    @Test
    @DisplayName("Capture timeout: order stays AUTHORIZED, no void, no refund, no stock release")
    void captureTimeoutLeavesOrderForReconciliation() {
        when(paymentClient.authorize(any(), anyString()))
                .thenAnswer(inv -> authorized(inv.getArgument(0)));
        when(paymentClient.capture(any(), anyString()))
                .thenThrow(new DownstreamServiceException("Capture timed out"));

        assertThatThrownBy(() -> service.createOrder(twoItemCardRequest(), KEY))
                .isInstanceOf(DownstreamServiceException.class)
                .hasMessage("Capture timed out");

        Order order = storedOrder();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PLACED);
        assertThat(order.getPaymentStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertThat(order.getPaymentId()).isEqualTo(PAYMENT_ID);
        verify(paymentClient, never()).voidPayment(any(), anyString());
        verify(paymentClient, never()).refund(any(), anyString());
        verify(inventoryClient, never()).release(any());
        verify(inventoryClient, never()).commit(any());
        verify(idempotencyService, never()).complete(any(), any(), any(), anyInt(), any());
    }

    // ------------------------------------------------------------------ failure after money moved

    @Test
    @DisplayName("Stock commit fails after capture: refund attempted, order flagged for reconciliation")
    void inventoryCommitFailureAfterCaptureTriggersRefund() {
        when(paymentClient.authorize(any(), anyString()))
                .thenAnswer(inv -> authorized(inv.getArgument(0)));
        when(paymentClient.capture(eq(PAYMENT_ID), anyString()))
                .thenAnswer(inv -> payment(storedOrderId(), "CAPTURED"));
        when(paymentClient.refund(eq(PAYMENT_ID), anyString()))
                .thenAnswer(inv -> payment(storedOrderId(), "REFUNDED"));
        when(inventoryClient.commit(any()))
                .thenAnswer(inv -> inventoryOp(inv.getArgument(0), "EXPIRED"));

        assertThatThrownBy(() -> service.createOrder(twoItemCardRequest(), KEY))
                .isInstanceOf(DownstreamServiceException.class)
                .hasMessageContaining("requires reconciliation");

        UUID orderId = storedOrderId();
        verify(paymentClient).refund(PAYMENT_ID,
                "order:" + orderId + ":payment:refund-after-inventory-failure");

        Order order = storedOrder();
        assertThat(order.getPaymentStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PLACED); // not CONFIRMED
        // Releasing here would be wrong: the commit outcome is not known for every item.
        verify(inventoryClient, never()).release(any());
        verify(idempotencyService, never()).complete(any(), any(), any(), anyInt(), any());
    }

    @Test
    @DisplayName("Stock commit fails after capture and the refund also fails: still a reconciliation error")
    void refundFailureIsSwallowedAndReconciliationErrorStillRaised() {
        when(paymentClient.authorize(any(), anyString()))
                .thenAnswer(inv -> authorized(inv.getArgument(0)));
        when(paymentClient.capture(eq(PAYMENT_ID), anyString()))
                .thenAnswer(inv -> payment(storedOrderId(), "CAPTURED"));
        when(paymentClient.refund(any(), anyString()))
                .thenThrow(new DownstreamServiceException("Refund timed out"));
        when(inventoryClient.commit(any()))
                .thenThrow(new DownstreamServiceException("Inventory Service unavailable"));

        assertThatThrownBy(() -> service.createOrder(twoItemCardRequest(), KEY))
                .isInstanceOf(DownstreamServiceException.class)
                .hasMessageContaining("requires reconciliation")
                .hasRootCauseMessage("Inventory Service unavailable");

        assertThat(storedOrder().getPaymentStatus()).isEqualTo(PaymentStatus.CAPTURED);
        verify(paymentClient).refund(eq(PAYMENT_ID), anyString());
    }

    // ------------------------------------------------------------------ helpers

    private static CreateOrderRequest request(PaymentMethod method, int quantityOfA) {
        return new CreateOrderRequest(List.of(new OrderItemRequest(PRODUCT_A, quantityOfA)), method);
    }

    private static CreateOrderRequest twoItemCardRequest() {
        return new CreateOrderRequest(
                List.of(new OrderItemRequest(PRODUCT_A, 2), new OrderItemRequest(PRODUCT_B, 1)),
                PaymentMethod.CARD);
    }

    private Optional<Order> findOwned(UUID orderId, UUID userId) {
        return Optional.ofNullable(ordersTable.get(orderId)).filter(o -> o.getUserId().equals(userId));
    }

    private Order storedOrder() {
        assertThat(ordersTable).hasSize(1);
        return ordersTable.values().iterator().next();
    }

    private UUID storedOrderId() {
        return storedOrder().getOrderId();
    }

    private static ReservationResponse reserved(UUID orderId, UUID productId, int quantity) {
        Instant now = Instant.now();
        return new ReservationResponse(UUID.randomUUID(), orderId, productId, quantity, "RESERVED",
                now, now.plusSeconds(900), now);
    }

    private static InventoryOperationResponse inventoryOp(UUID reservationId, String status) {
        return new InventoryOperationResponse(reservationId, null, null, null, status);
    }

    private static PaymentResponse authorized(PaymentRequest request) {
        return payment(request.orderId(), "AUTHORIZED");
    }

    private static PaymentResponse payment(UUID orderId, String status) {
        Instant now = Instant.now();
        return new PaymentResponse(PAYMENT_ID, orderId, USER_ID, PaymentMethod.CARD, status,
                null, "INR", "prov_123", null, null, now, now, now, null, null, null);
    }

    private static PaymentResponse declined(PaymentRequest request) {
        Instant now = Instant.now();
        return new PaymentResponse(PAYMENT_ID, request.orderId(), USER_ID, PaymentMethod.CARD, "FAILED",
                request.amount(), "INR", "prov_123", "CARD_DECLINED", "Card declined by issuer",
                now, now, null, null, null, null);
    }

    private void assertIdempotencyCompletedWith(OrderResponse response) {
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(idempotencyService).complete(eq(USER_ID), eq(KEY), anyString(), eq(201), body.capture());
        assertThat(objectMapper.readValue(body.getValue(), OrderResponse.class)).isEqualTo(response);
    }
}
