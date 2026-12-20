package com.cinema.reservation.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PaymentStatusTest {

    @ParameterizedTest(name = "{0} -> {1}: {2}")
    @CsvSource({
            "NEW,AUTH_PENDING,true", "AUTH_PENDING,UNKNOWN,true", "UNKNOWN,AUTHORIZED,true", "UNKNOWN,CAPTURED,true",
            "AUTHORIZED,CAPTURE_PENDING,true", "CAPTURE_PENDING,CAPTURED,true", "CAPTURED,REFUND_PENDING,true",
            "VOID_PENDING,REFUND_PENDING,true", "REFUND_PENDING,REFUNDED,true",
            // monotonicity: a payment never moves "backwards" (e.g. out-of-order webhooks)
            "CAPTURED,AUTHORIZED,false", "REFUNDED,CAPTURED,false", "DECLINED,AUTHORIZED,false", "VOIDED,CAPTURED,false",
            "CAPTURED,DECLINED,false", "REFUND_PENDING,CAPTURED,false"})
    void transitionTable(PaymentStatus from, PaymentStatus to, boolean allowed) {
        assertThat(from.canTransitionTo(to)).isEqualTo(allowed);
    }

    @Test
    void timeoutNeverLeadsDirectlyToDeclined() {
        // AUTH_PENDING may become UNKNOWN; UNKNOWN only becomes DECLINED if the provider says so (reconciliation)
        assertThat(PaymentStatus.AUTH_PENDING.canTransitionTo(PaymentStatus.UNKNOWN)).isTrue();
        assertThat(PaymentStatus.CAPTURE_PENDING.canTransitionTo(PaymentStatus.DECLINED)).isFalse();
    }
}
