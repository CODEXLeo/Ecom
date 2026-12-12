package com.microservice.payments.payment.state;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.microservice.payments.exception.InvalidPaymentStateException;
import com.microservice.payments.payment.entity.PaymentStatus;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Pins the payment lifecycle: exactly which status changes are allowed.
 *
 * <p>The expected table below is written out independently of the implementation. Every one of
 * the 36 (current, target) pairs is checked, so adding or removing a transition in
 * {@link PaymentStateMachineImpl} without updating this table fails the build.
 */
class PaymentStateMachineImplTest {

    private static final Map<PaymentStatus, Set<PaymentStatus>> ALLOWED = Map.of(
            PaymentStatus.PENDING, EnumSet.of(PaymentStatus.AUTHORIZED, PaymentStatus.FAILED),
            PaymentStatus.AUTHORIZED, EnumSet.of(
                    PaymentStatus.CAPTURED, PaymentStatus.VOIDED, PaymentStatus.FAILED),
            PaymentStatus.CAPTURED, EnumSet.of(PaymentStatus.REFUNDED),
            PaymentStatus.FAILED, EnumSet.noneOf(PaymentStatus.class),
            PaymentStatus.VOIDED, EnumSet.noneOf(PaymentStatus.class),
            PaymentStatus.REFUNDED, EnumSet.noneOf(PaymentStatus.class));

    private final PaymentStateMachine stateMachine = new PaymentStateMachineImpl();

    static Stream<Arguments> everyPair() {
        return Stream.of(PaymentStatus.values())
                .flatMap(current -> Stream.of(PaymentStatus.values())
                        .map(target -> Arguments.of(
                                current, target, ALLOWED.get(current).contains(target))));
    }

    @ParameterizedTest(name = "{0} -> {1} allowed = {2}")
    @MethodSource("everyPair")
    void canTransitionMatchesTheLifecycleTable(
            PaymentStatus current, PaymentStatus target, boolean expected) {

        assertThat(stateMachine.canTransition(current, target)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0} -> {1} allowed = {2}")
    @MethodSource("everyPair")
    void validateTransitionThrowsExactlyForForbiddenMoves(
            PaymentStatus current, PaymentStatus target, boolean allowed) {

        if (allowed) {
            assertThatCode(() -> stateMachine.validateTransition(current, target))
                    .doesNotThrowAnyException();
        } else {
            assertThatThrownBy(() -> stateMachine.validateTransition(current, target))
                    .isInstanceOf(InvalidPaymentStateException.class)
                    .hasMessageContaining(current + " -> " + target);
        }
    }

    @Test
    @DisplayName("FAILED, VOIDED and REFUNDED are final: nothing can follow them")
    void terminalStatesHaveNoWayOut() {
        for (PaymentStatus terminal : EnumSet.of(
                PaymentStatus.FAILED, PaymentStatus.VOIDED, PaymentStatus.REFUNDED)) {
            for (PaymentStatus target : PaymentStatus.values()) {
                assertThat(stateMachine.canTransition(terminal, target))
                        .as("%s -> %s", terminal, target)
                        .isFalse();
            }
        }
    }

    @Test
    @DisplayName("Money can only be refunded after it was captured")
    void refundOnlyFromCaptured() {
        for (PaymentStatus current : PaymentStatus.values()) {
            assertThat(stateMachine.canTransition(current, PaymentStatus.REFUNDED))
                    .as("%s -> REFUNDED", current)
                    .isEqualTo(current == PaymentStatus.CAPTURED);
        }
    }

    @Test
    @DisplayName("A captured payment cannot be voided; it must be refunded")
    void capturedCannotBeVoided() {
        assertThat(stateMachine.canTransition(PaymentStatus.CAPTURED, PaymentStatus.VOIDED))
                .isFalse();
    }

    @Test
    @DisplayName("A null status is rejected as an invalid transition, not a NullPointerException")
    void nullStatusIsRejectedCleanly() {
        assertThat(stateMachine.canTransition(null, PaymentStatus.AUTHORIZED)).isFalse();
        assertThat(stateMachine.canTransition(PaymentStatus.PENDING, null)).isFalse();

        assertThatThrownBy(() -> stateMachine.validateTransition(null, PaymentStatus.AUTHORIZED))
                .isInstanceOf(InvalidPaymentStateException.class);
        assertThatThrownBy(() -> stateMachine.validateTransition(PaymentStatus.PENDING, null))
                .isInstanceOf(InvalidPaymentStateException.class);
    }
}
