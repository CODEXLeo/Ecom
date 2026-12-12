package com.microservice.payments.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.microservice.payments.config.properties.PaymentProperties;
import com.microservice.payments.exception.IdempotencyInProgressException;
import com.microservice.payments.exception.IdempotencyKeyConflictException;
import com.microservice.payments.exception.IdempotencyReplayException;
import com.microservice.payments.exception.InvalidPaymentStateException;
import com.microservice.payments.exception.KnownPaymentProviderFailureException;
import com.microservice.payments.exception.PaymentConflictException;
import com.microservice.payments.exception.PaymentNotFoundException;
import com.microservice.payments.exception.PaymentProviderException;
import com.microservice.payments.idempotency.service.IdempotencyResult;
import com.microservice.payments.idempotency.service.IdempotencyService;
import com.microservice.payments.idempotency.service.RequestHashService;
import com.microservice.payments.payment.dto.request.AuthorizePaymentRequest;
import com.microservice.payments.payment.dto.response.PaymentResponse;
import com.microservice.payments.payment.entity.Payment;
import com.microservice.payments.payment.entity.PaymentMethod;
import com.microservice.payments.payment.entity.PaymentStatus;
import com.microservice.payments.payment.mapper.PaymentMapper;
import com.microservice.payments.payment.repository.PaymentRepository;
import com.microservice.payments.payment.state.PaymentStateMachineImpl;
import com.microservice.payments.provider.PaymentProvider;
import com.microservice.payments.provider.dto.ProviderAuthorizationRequest;
import com.microservice.payments.provider.dto.ProviderAuthorizationResponse;
import com.microservice.payments.provider.dto.ProviderOperationResponse;
import com.microservice.payments.security.CurrentUser;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Unit tests for {@link PaymentServiceImpl}: authorize, capture, void, refund and lookup.
 *
 * <p>Only the payment provider is a Mockito mock. The payments table is an in-memory map, the
 * idempotency store is an in-memory fake that follows the same rules as
 * {@code IdempotencyServiceImpl} (same key + same request replays, same key + different request
 * conflicts, an unfinished attempt blocks until it expires), and the entity, the state machine,
 * the mapper, the JSON mapper and the request hashing are all real. So every status change in
 * these tests goes through the real {@link Payment} rules.
 *
 * <p>Each test checks the final payment state, what was (and was not) sent to the provider, and
 * whether the idempotency key was completed, because those three together decide whether money
 * can be charged twice or lost track of.
 */
class PaymentServiceImplTest {

    private static final UUID USER_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OTHER_USER = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID ORDER_ID = UUID.fromString("0000000a-0000-0000-0000-00000000000a");
    private static final BigDecimal AMOUNT = new BigDecimal("1119.00");
    private static final String KEY = "order:0000000a:payment:authorize";

    private PaymentProvider provider;
    private FakeIdempotencyStore idempotency;
    private Map<UUID, Payment> paymentsTable;
    private UUID currentUserId;

    private PaymentServiceImpl service;

    @BeforeEach
    void setUp() {
        provider = mock(PaymentProvider.class);
        when(provider.authorize(any(), anyString())).thenAnswer(PaymentServiceImplTest::authorizedByProvider);
        when(provider.capture(anyString(), anyString())).thenReturn(ProviderOperationResponse.success());
        when(provider.voidPayment(anyString(), anyString())).thenReturn(ProviderOperationResponse.success());
        when(provider.refund(anyString(), anyString())).thenReturn(ProviderOperationResponse.success());

        paymentsTable = new HashMap<>();
        PaymentRepository repository = mock(PaymentRepository.class);
        when(repository.saveAndFlush(any(Payment.class))).thenAnswer(inv -> {
            Payment payment = inv.getArgument(0);
            paymentsTable.put(payment.getPaymentId(), payment);
            return payment;
        });
        when(repository.findById(any()))
                .thenAnswer(inv -> Optional.ofNullable(paymentsTable.get(inv.<UUID>getArgument(0))));
        when(repository.findByIdForUpdate(any()))
                .thenAnswer(inv -> Optional.ofNullable(paymentsTable.get(inv.<UUID>getArgument(0))));
        when(repository.findByOrderIdForUpdate(any())).thenAnswer(inv -> paymentsTable.values().stream()
                .filter(p -> p.getOrderId().equals(inv.getArgument(0)))
                .findFirst());
        when(repository.findByPaymentIdAndUserId(any(), any())).thenAnswer(inv ->
                Optional.ofNullable(paymentsTable.get(inv.<UUID>getArgument(0)))
                        .filter(p -> p.getUserId().equals(inv.getArgument(1))));

        // TransactionTemplate only needs begin/commit to succeed; there is no database here.
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        currentUserId = USER_ID;
        CurrentUser currentUser = mock(CurrentUser.class);
        when(currentUser.userId()).thenAnswer(inv -> currentUserId);

        ObjectMapper objectMapper = JsonMapper.builder().build();
        idempotency = new FakeIdempotencyStore();

        service = new PaymentServiceImpl(
                repository,
                new PaymentMapper(),
                provider,
                new PaymentStateMachineImpl(),
                idempotency,
                new RequestHashService(objectMapper),
                objectMapper,
                new PaymentProperties(true, Duration.ofMinutes(5), 128),
                currentUser,
                transactionManager);
    }

    // ================================================================== authorize

    @Nested
    @DisplayName("authorize")
    class Authorize {

        @Test
        @DisplayName("Success: payment AUTHORIZED with the provider's ID, idempotency completed with 201")
        void successAuthorizes() {
            PaymentResponse response = service.authorize(cardRequest(AMOUNT), KEY);

            UUID expectedId = UUID.nameUUIDFromBytes(
                    ("payment:" + USER_ID + ":" + KEY).getBytes(StandardCharsets.UTF_8));
            assertThat(response.paymentId()).isEqualTo(expectedId);
            assertThat(response.status()).isEqualTo(PaymentStatus.AUTHORIZED);
            assertThat(response.providerPaymentId()).isEqualTo(providerIdFor(expectedId));
            assertThat(response.amount()).isEqualByComparingTo(AMOUNT);
            assertThat(stored(expectedId).getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);

            ArgumentCaptor<ProviderAuthorizationRequest> sent =
                    ArgumentCaptor.forClass(ProviderAuthorizationRequest.class);
            verify(provider).authorize(sent.capture(),
                    eq("payment:" + expectedId + ":authorize:" + KEY));
            assertThat(sent.getValue().orderId()).isEqualTo(ORDER_ID);
            assertThat(sent.getValue().amount()).isEqualByComparingTo(AMOUNT);

            assertThat(idempotency.completedStatus(USER_ID, KEY)).isEqualTo(201);
        }

        @Test
        @DisplayName("Retry with the same key and body: original result replayed, provider called once")
        void sameKeyReplaysWithoutSecondCharge() {
            PaymentResponse first = service.authorize(cardRequest(AMOUNT), KEY);
            PaymentResponse second = service.authorize(cardRequest(AMOUNT), KEY);

            assertThat(second.paymentId()).isEqualTo(first.paymentId());
            assertThat(second.status()).isEqualTo(PaymentStatus.AUTHORIZED);
            verify(provider, times(1)).authorize(any(), anyString());
            assertThat(paymentsTable).hasSize(1);
        }

        @Test
        @DisplayName("Same key with a different amount: rejected as a conflict, nothing charged again")
        void sameKeyDifferentBodyConflicts() {
            service.authorize(cardRequest(AMOUNT), KEY);

            assertThatThrownBy(() -> service.authorize(cardRequest(new BigDecimal("1.00")), KEY))
                    .isInstanceOf(IdempotencyKeyConflictException.class);
            verify(provider, times(1)).authorize(any(), anyString());
        }

        @Test
        @DisplayName("Second request in flight with the same key: refused while the first is unfinished")
        void inFlightSameKeyIsRefused() {
            when(provider.authorize(any(), anyString()))
                    .thenThrow(new PaymentProviderException("read timed out"));
            assertThatThrownBy(() -> service.authorize(cardRequest(AMOUNT), KEY))
                    .isInstanceOf(PaymentProviderException.class);

            assertThatThrownBy(() -> service.authorize(cardRequest(AMOUNT), KEY))
                    .isInstanceOf(IdempotencyInProgressException.class);
            verify(provider, times(1)).authorize(any(), anyString());
        }

        @Test
        @DisplayName("Known decline: payment FAILED with the provider's reason; a retry replays it")
        void declineFailsAndReplays() {
            when(provider.authorize(any(), anyString())).thenReturn(
                    new ProviderAuthorizationResponse(false, null, "CARD_DECLINED", "Insufficient funds"));

            PaymentResponse response = service.authorize(cardRequest(AMOUNT), KEY);

            assertThat(response.status()).isEqualTo(PaymentStatus.FAILED);
            assertThat(response.failureCode()).isEqualTo("CARD_DECLINED");
            assertThat(response.providerPaymentId()).isNull();
            assertThat(idempotency.completedStatus(USER_ID, KEY)).isEqualTo(201);

            PaymentResponse replay = service.authorize(cardRequest(AMOUNT), KEY);
            assertThat(replay.status()).isEqualTo(PaymentStatus.FAILED);
            verify(provider, times(1)).authorize(any(), anyString());
        }

        @Test
        @DisplayName("Provider timeout: outcome unknown, so the payment stays PENDING, not FAILED, "
                + "and the key is left unfinished")
        void timeoutLeavesPaymentPending() {
            when(provider.authorize(any(), anyString()))
                    .thenThrow(new PaymentProviderException("read timed out"));

            assertThatThrownBy(() -> service.authorize(cardRequest(AMOUNT), KEY))
                    .isInstanceOf(PaymentProviderException.class);

            Payment payment = onlyPayment();
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PENDING);
            assertThat(payment.getFailureCode()).isNull();
            assertThat(idempotency.isCompleted(USER_ID, KEY)).isFalse();
        }

        @Test
        @DisplayName("Retry after a timeout: same payment resumed with the same provider key, "
                + "so the provider can recognise the repeat")
        void retryAfterTimeoutResumesSamePayment() {
            when(provider.authorize(any(), anyString()))
                    .thenThrow(new PaymentProviderException("read timed out"))
                    .thenAnswer(PaymentServiceImplTest::authorizedByProvider);

            assertThatThrownBy(() -> service.authorize(cardRequest(AMOUNT), KEY))
                    .isInstanceOf(PaymentProviderException.class);
            UUID paymentId = onlyPayment().getPaymentId();

            idempotency.expire(USER_ID, KEY); // the unfinished attempt's record times out
            PaymentResponse response = service.authorize(cardRequest(AMOUNT), KEY);

            assertThat(response.paymentId()).isEqualTo(paymentId);
            assertThat(response.status()).isEqualTo(PaymentStatus.AUTHORIZED);
            assertThat(paymentsTable).hasSize(1);
            verify(provider, times(2)).authorize(any(),
                    eq("payment:" + paymentId + ":authorize:" + KEY));
            assertThat(idempotency.completedStatus(USER_ID, KEY)).isEqualTo(201);
        }

        @Test
        @DisplayName("Provider says success but gives no payment ID: ambiguous, so not marked AUTHORIZED")
        void successWithoutProviderIdIsNotTrusted() {
            when(provider.authorize(any(), anyString()))
                    .thenReturn(new ProviderAuthorizationResponse(true, " ", null, null));

            assertThatThrownBy(() -> service.authorize(cardRequest(AMOUNT), KEY))
                    .isInstanceOf(PaymentProviderException.class);

            assertThat(onlyPayment().getStatus()).isEqualTo(PaymentStatus.PENDING);
            assertThat(idempotency.isCompleted(USER_ID, KEY)).isFalse();
        }

        @Test
        @DisplayName("One payment per order: a second key for the same order is rejected before the provider")
        void secondPaymentForSameOrderIsRejected() {
            service.authorize(cardRequest(AMOUNT), KEY);

            assertThatThrownBy(() -> service.authorize(cardRequest(AMOUNT), "a-different-key"))
                    .isInstanceOf(PaymentConflictException.class);
            verify(provider, times(1)).authorize(any(), anyString());
            assertThat(paymentsTable).hasSize(1);
        }

        @Test
        @DisplayName("Cash on delivery is refused: it must never reach the payment service")
        void codIsRejected() {
            AuthorizePaymentRequest cod =
                    new AuthorizePaymentRequest(ORDER_ID, USER_ID, PaymentMethod.COD, AMOUNT, "INR");

            assertThatThrownBy(() -> service.authorize(cod, KEY))
                    .isInstanceOf(IllegalArgumentException.class);
            verifyNoInteractions(provider);
            assertThat(paymentsTable).isEmpty();
        }

        @Test
        @DisplayName("Zero amount and missing key are refused before anything is stored or charged")
        void invalidInputIsRejectedEarly() {
            assertThatThrownBy(() -> service.authorize(cardRequest(BigDecimal.ZERO), KEY))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.authorize(cardRequest(AMOUNT), "  "))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.authorize(cardRequest(AMOUNT), "k".repeat(129)))
                    .isInstanceOf(IllegalArgumentException.class);

            verifyNoInteractions(provider);
            assertThat(paymentsTable).isEmpty();
        }
    }

    // ================================================================== capture, void, refund

    @Nested
    @DisplayName("capture, void and refund")
    class Operations {

        @Test
        @DisplayName("Capture an authorized payment: CAPTURED, provider asked once with its own key")
        void captureAuthorized() {
            PaymentResponse authorized = service.authorize(cardRequest(AMOUNT), KEY);
            UUID id = authorized.paymentId();

            PaymentResponse captured = service.capture(id, "capture-1");

            assertThat(captured.status()).isEqualTo(PaymentStatus.CAPTURED);
            assertThat(captured.capturedAt()).isNotNull();
            verify(provider).capture(providerIdFor(id), "payment:" + id + ":capture:capture-1");
            assertThat(idempotency.completedStatus(USER_ID, "capture-1")).isEqualTo(200);
        }

        @Test
        @DisplayName("Void an authorized payment: VOIDED, nothing was ever captured")
        void voidAuthorized() {
            UUID id = service.authorize(cardRequest(AMOUNT), KEY).paymentId();

            PaymentResponse voided = service.voidPayment(id, "void-1");

            assertThat(voided.status()).isEqualTo(PaymentStatus.VOIDED);
            verify(provider).voidPayment(providerIdFor(id), "payment:" + id + ":void:void-1");
            verify(provider, never()).capture(anyString(), anyString());
        }

        @Test
        @DisplayName("Refund a captured payment: REFUNDED")
        void refundCaptured() {
            UUID id = service.authorize(cardRequest(AMOUNT), KEY).paymentId();
            service.capture(id, "capture-1");

            PaymentResponse refunded = service.refund(id, "refund-1");

            assertThat(refunded.status()).isEqualTo(PaymentStatus.REFUNDED);
            assertThat(refunded.refundedAt()).isNotNull();
            verify(provider).refund(providerIdFor(id), "payment:" + id + ":refund:refund-1");
        }

        @Test
        @DisplayName("Capture retried with the same key: replayed, the provider captures only once")
        void captureReplayDoesNotCaptureTwice() {
            UUID id = service.authorize(cardRequest(AMOUNT), KEY).paymentId();

            service.capture(id, "capture-1");
            PaymentResponse again = service.capture(id, "capture-1");

            assertThat(again.status()).isEqualTo(PaymentStatus.CAPTURED);
            verify(provider, times(1)).capture(anyString(), anyString());
        }

        @Test
        @DisplayName("Provider rejects the capture: payment stays AUTHORIZED, the 502 is stored "
                + "and replayed without asking the provider again")
        void captureFailureIsStoredAndReplayed() {
            UUID id = service.authorize(cardRequest(AMOUNT), KEY).paymentId();
            when(provider.capture(anyString(), anyString()))
                    .thenReturn(ProviderOperationResponse.failure("AUTH_EXPIRED", "Authorization expired"));

            assertThatThrownBy(() -> service.capture(id, "capture-1"))
                    .isInstanceOf(KnownPaymentProviderFailureException.class)
                    .hasMessageContaining("AUTH_EXPIRED");
            assertThat(stored(id).getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
            assertThat(idempotency.completedStatus(USER_ID, "capture-1")).isEqualTo(502);

            assertThatThrownBy(() -> service.capture(id, "capture-1"))
                    .isInstanceOfSatisfying(IdempotencyReplayException.class,
                            e -> assertThat(e.getResponseStatus()).isEqualTo(502));
            verify(provider, times(1)).capture(anyString(), anyString());
        }

        @Test
        @DisplayName("Capture a payment that was never authorized: refused before the provider")
        void captureWithoutAuthorizationIsRefused() {
            when(provider.authorize(any(), anyString()))
                    .thenThrow(new PaymentProviderException("read timed out"));
            assertThatThrownBy(() -> service.authorize(cardRequest(AMOUNT), KEY))
                    .isInstanceOf(PaymentProviderException.class);
            UUID pendingId = onlyPayment().getPaymentId();

            assertThatThrownBy(() -> service.capture(pendingId, "capture-1"))
                    .isInstanceOf(InvalidPaymentStateException.class);
            verify(provider, never()).capture(anyString(), anyString());
            assertThat(stored(pendingId).getStatus()).isEqualTo(PaymentStatus.PENDING);
        }

        @Test
        @DisplayName("Unknown payment ID: not found, provider never called")
        void unknownPaymentIsNotFound() {
            assertThatThrownBy(() -> service.capture(UUID.randomUUID(), "capture-1"))
                    .isInstanceOf(PaymentNotFoundException.class);
            verifyNoInteractions(provider);
        }
    }

    // ================================================================== lookup

    @Nested
    @DisplayName("getPayment")
    class Lookup {

        @Test
        @DisplayName("The owner can read their payment")
        void ownerCanRead() {
            UUID id = service.authorize(cardRequest(AMOUNT), KEY).paymentId();

            assertThat(service.getPayment(id).paymentId()).isEqualTo(id);
        }

        @Test
        @DisplayName("Another user gets 'not found', which does not reveal that the payment exists")
        void otherUserGetsNotFound() {
            UUID id = service.authorize(cardRequest(AMOUNT), KEY).paymentId();
            currentUserId = OTHER_USER;

            assertThatThrownBy(() -> service.getPayment(id))
                    .isInstanceOf(PaymentNotFoundException.class);
        }
    }

    // ================================================================== helpers

    private static AuthorizePaymentRequest cardRequest(BigDecimal amount) {
        return new AuthorizePaymentRequest(ORDER_ID, USER_ID, PaymentMethod.CARD, amount, "INR");
    }

    /**
     * Provider approves and returns its own payment ID. Null-safe because Mockito calls the current
     * answer once, with null arguments, whenever a test re-stubs {@code authorize} with when(...).
     */
    private static ProviderAuthorizationResponse authorizedByProvider(
            org.mockito.invocation.InvocationOnMock inv) {
        ProviderAuthorizationRequest req = inv.getArgument(0);
        return req == null
                ? null
                : new ProviderAuthorizationResponse(true, providerIdFor(req.paymentId()), null, null);
    }

    private static String providerIdFor(UUID paymentId) {
        return "prov_" + paymentId;
    }

    private Payment stored(UUID paymentId) {
        return paymentsTable.get(paymentId);
    }

    private Payment onlyPayment() {
        assertThat(paymentsTable).hasSize(1);
        return paymentsTable.values().iterator().next();
    }

    /**
     * In-memory idempotency store with the same rules as {@code IdempotencyServiceImpl}: a new key
     * starts an attempt; the same key with a different request hash is a conflict; a completed key
     * replays its stored response; an unfinished attempt blocks retries until it expires, after
     * which a retry takes it over.
     */
    private static final class FakeIdempotencyStore implements IdempotencyService {

        private static final class Entry {
            String hash;
            Integer status;
            String body;
            boolean expired;
        }

        private final Map<String, Entry> entries = new HashMap<>();

        @Override
        public IdempotencyResult begin(UUID userId, String key, String hash) {
            Entry entry = entries.get(id(userId, key));
            if (entry == null) {
                entry = new Entry();
                entry.hash = hash;
                entries.put(id(userId, key), entry);
                return IdempotencyResult.process();
            }
            if (!entry.hash.equals(hash)) {
                throw new IdempotencyKeyConflictException("Idempotency-Key reused with a different request");
            }
            if (entry.status != null) {
                return IdempotencyResult.replay(entry.status, entry.body);
            }
            if (entry.expired) {
                entry.expired = false;
                return IdempotencyResult.process();
            }
            throw new IdempotencyInProgressException("Request with this Idempotency-Key is in progress");
        }

        @Override
        public void complete(UUID userId, String key, String hash, int status, String body) {
            finish(userId, key, hash, status, body);
        }

        @Override
        public void completeFailure(UUID userId, String key, String hash, int status, String body) {
            finish(userId, key, hash, status, body);
        }

        private void finish(UUID userId, String key, String hash, int status, String body) {
            Entry entry = entries.get(id(userId, key));
            assertThat(entry).as("complete() without begin() for key %s", key).isNotNull();
            assertThat(entry.hash).isEqualTo(hash);
            entry.status = status;
            entry.body = body;
        }

        void expire(UUID userId, String key) {
            entries.get(id(userId, key)).expired = true;
        }

        boolean isCompleted(UUID userId, String key) {
            Entry entry = entries.get(id(userId, key));
            return entry != null && entry.status != null;
        }

        Integer completedStatus(UUID userId, String key) {
            Entry entry = entries.get(id(userId, key));
            return entry == null ? null : entry.status;
        }

        private static String id(UUID userId, String key) {
            return userId + "|" + key;
        }
    }
}
