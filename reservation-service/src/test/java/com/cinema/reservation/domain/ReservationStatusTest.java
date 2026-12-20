package com.cinema.reservation.domain;

import static com.cinema.reservation.domain.ReservationStatus.COMPLETED;
import static com.cinema.reservation.domain.ReservationStatus.EXPIRED;
import static com.cinema.reservation.domain.ReservationStatus.FAILED;
import static com.cinema.reservation.domain.ReservationStatus.PAYMENT_AUTHORIZED;
import static com.cinema.reservation.domain.ReservationStatus.PAYMENT_CAPTURED;
import static com.cinema.reservation.domain.ReservationStatus.PAYMENT_PENDING;
import static com.cinema.reservation.domain.ReservationStatus.PAYMENT_UNKNOWN;
import static com.cinema.reservation.domain.ReservationStatus.PENDING;
import static com.cinema.reservation.domain.ReservationStatus.REFUNDED;
import static com.cinema.reservation.domain.ReservationStatus.REFUND_PENDING;
import static com.cinema.reservation.domain.ReservationStatus.SEATS_HELD;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ReservationStatusTest {

    @ParameterizedTest(name = "{0} -> {1} allowed")
    @CsvSource({
            "PENDING,SEATS_HELD", "SEATS_HELD,PAYMENT_PENDING", "PAYMENT_PENDING,PAYMENT_AUTHORIZED",
            "PAYMENT_PENDING,PAYMENT_UNKNOWN", "PAYMENT_PENDING,SEATS_HELD", "PAYMENT_UNKNOWN,PAYMENT_CAPTURED",
            "PAYMENT_AUTHORIZED,PAYMENT_CAPTURED", "PAYMENT_CAPTURED,COMPLETED", "COMPLETED,REFUND_PENDING",
            "EXPIRED,REFUND_PENDING", "REFUND_PENDING,REFUNDED", "SEATS_HELD,EXPIRED", "SEATS_HELD,CANCELLED"})
    void validTransitions(ReservationStatus from, ReservationStatus to) {
        assertThat(from.canTransitionTo(to)).isTrue();
    }

    @ParameterizedTest(name = "{0} -> {1} rejected")
    @CsvSource({
            "PENDING,COMPLETED", "SEATS_HELD,COMPLETED", "PAYMENT_PENDING,COMPLETED", "PAYMENT_UNKNOWN,COMPLETED",
            "PAYMENT_AUTHORIZED,COMPLETED", "PAYMENT_CAPTURED,EXPIRED", "PAYMENT_CAPTURED,FAILED",
            "COMPLETED,SEATS_HELD", "REFUNDED,COMPLETED", "EXPIRED,SEATS_HELD", "FAILED,COMPLETED", "CANCELLED,SEATS_HELD"})
    void invalidTransitions(ReservationStatus from, ReservationStatus to) {
        assertThat(from.canTransitionTo(to)).isFalse();
    }

    @Test
    void onlyPaymentCapturedCanReachCompleted() {
        EnumSet<ReservationStatus> sources = EnumSet.noneOf(ReservationStatus.class);
        for (ReservationStatus s : ReservationStatus.values()) {
            if (s.canTransitionTo(COMPLETED)) {
                sources.add(s);
            }
        }
        assertThat(sources).containsExactly(PAYMENT_CAPTURED);
    }

    @Test
    void capturedPaymentIsNeverExpirable() {
        assertThat(ReservationStatus.expirable()).doesNotContain(PAYMENT_CAPTURED, COMPLETED)
                .contains(SEATS_HELD, PAYMENT_PENDING, PAYMENT_UNKNOWN, PAYMENT_AUTHORIZED);
    }

    @Test
    void terminalFailuresCanOnlyMoveToCompensation() {
        for (ReservationStatus s : EnumSet.of(FAILED, EXPIRED)) {
            assertThat(s.allowedTargets()).containsExactly(REFUND_PENDING);
        }
        assertThat(REFUNDED.allowedTargets()).isEmpty();
        assertThat(PENDING.isHoldingSeats()).isFalse();
    }
}
