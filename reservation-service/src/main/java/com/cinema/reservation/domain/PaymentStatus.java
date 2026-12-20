package com.cinema.reservation.domain;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Our view of the payment at the provider. It is separate from the reservation state because the two can
 * diverge. For example, a reservation is EXPIRED while its payment is still AUTHORIZED and must be voided.
 *
 * <p>{@code UNKNOWN} means "a request may have reached the provider and we don't know the result".
 * It is never treated as failure. It is resolved by reconciliation (status lookup by merchant reference)
 * or by a webhook.
 */
public enum PaymentStatus {
    NEW,
    AUTH_PENDING,
    AUTHORIZED,
    CAPTURE_PENDING,
    CAPTURED,
    UNKNOWN,
    DECLINED,
    ABANDONED,
    VOID_PENDING,
    VOIDED,
    REFUND_PENDING,
    REFUNDED;

    private static final Map<PaymentStatus, Set<PaymentStatus>> TRANSITIONS = new EnumMap<>(PaymentStatus.class);

    static {
        allow(NEW, AUTH_PENDING, ABANDONED);
        allow(AUTH_PENDING, NEW, AUTHORIZED, CAPTURED, DECLINED, UNKNOWN, ABANDONED);
        allow(UNKNOWN, NEW, AUTHORIZED, CAPTURED, DECLINED, ABANDONED, VOIDED, VOID_PENDING, REFUND_PENDING, REFUNDED);
        allow(AUTHORIZED, CAPTURE_PENDING, CAPTURED, VOID_PENDING, VOIDED);
        allow(CAPTURE_PENDING, AUTHORIZED, CAPTURED, UNKNOWN, VOID_PENDING);
        allow(CAPTURED, REFUND_PENDING, REFUNDED);
        // ABANDONED: we gave up on an attempt the provider had no record of. A late provider event can still appear.
        allow(ABANDONED, AUTHORIZED, CAPTURED, VOID_PENDING, REFUND_PENDING);
        allow(VOID_PENDING, VOIDED, REFUND_PENDING);
        allow(REFUND_PENDING, REFUNDED);
        allow(DECLINED);
        allow(VOIDED);
        allow(REFUNDED);
    }

    private static void allow(PaymentStatus from, PaymentStatus... to) {
        Set<PaymentStatus> targets = EnumSet.noneOf(PaymentStatus.class);
        targets.addAll(List.of(to));
        TRANSITIONS.put(from, targets);
    }

    public boolean canTransitionTo(PaymentStatus target) {
        return TRANSITIONS.getOrDefault(this, Set.of()).contains(target);
    }

    public Set<PaymentStatus> allowedTargets() {
        return Set.copyOf(TRANSITIONS.getOrDefault(this, Set.of()));
    }

    /** Money has (or may have) moved and has not been returned. */
    public boolean holdsFunds() {
        return this == AUTHORIZED || this == CAPTURE_PENDING || this == CAPTURED;
    }
}
