package com.cinema.reservation.domain;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Reservation state machine. The transition table is the single source of truth. Every state change
 * in the database is a conditional {@code UPDATE ... WHERE status = :expected} and is validated against this
 * table first, so an invalid transition is rejected before any write.
 *
 * <pre>
 * PENDING ──► SEATS_HELD ──► PAYMENT_PENDING ──► PAYMENT_AUTHORIZED ──► PAYMENT_CAPTURED ──► COMPLETED
 *                │  ▲              │   │                │                     │                │
 *                │  └──(not sent)──┘   ▼                ▼                     ▼                ▼
 *                │              PAYMENT_UNKNOWN ◄───────┘               REFUND_PENDING ◄── (cancel)
 *                ▼                                                            │
 *        EXPIRED / CANCELLED / FAILED ──(late capture)──► REFUND_PENDING ──► REFUNDED
 * </pre>
 */
public enum ReservationStatus {
    PENDING,
    SEATS_HELD,
    PAYMENT_PENDING,
    PAYMENT_UNKNOWN,
    PAYMENT_AUTHORIZED,
    PAYMENT_CAPTURED,
    COMPLETED,
    FAILED,
    EXPIRED,
    CANCELLED,
    REFUND_PENDING,
    REFUNDED;

    private static final Map<ReservationStatus, Set<ReservationStatus>> TRANSITIONS = new EnumMap<>(ReservationStatus.class);

    static {
        allow(PENDING, SEATS_HELD, FAILED);
        // SEATS_HELD -> PAYMENT_PENDING: saga claims the payment step.
        allow(SEATS_HELD, PAYMENT_PENDING, EXPIRED, CANCELLED, FAILED);
        // PAYMENT_PENDING -> SEATS_HELD: the provider call was definitely not sent (breaker open, bulkhead full).
        allow(PAYMENT_PENDING, SEATS_HELD, PAYMENT_AUTHORIZED, PAYMENT_CAPTURED, PAYMENT_UNKNOWN, FAILED, EXPIRED);
        // PAYMENT_UNKNOWN is resolved only by reconciliation (status lookup) or a webhook.
        allow(PAYMENT_UNKNOWN, SEATS_HELD, PAYMENT_AUTHORIZED, PAYMENT_CAPTURED, FAILED, EXPIRED);
        allow(PAYMENT_AUTHORIZED, PAYMENT_CAPTURED, PAYMENT_UNKNOWN, FAILED, EXPIRED);
        // A captured payment is never expired: we either confirm the seats or refund.
        allow(PAYMENT_CAPTURED, COMPLETED, REFUND_PENDING);
        allow(COMPLETED, REFUND_PENDING);
        // Late success after a terminal failure: money was taken, so it must be returned.
        allow(EXPIRED, REFUND_PENDING);
        allow(FAILED, REFUND_PENDING);
        allow(CANCELLED, REFUND_PENDING);
        allow(REFUND_PENDING, REFUNDED);
        allow(REFUNDED);
    }

    private static void allow(ReservationStatus from, ReservationStatus... to) {
        Set<ReservationStatus> targets = EnumSet.noneOf(ReservationStatus.class);
        targets.addAll(java.util.List.of(to));
        TRANSITIONS.put(from, Collections.unmodifiableSet(targets));
    }

    public boolean canTransitionTo(ReservationStatus target) {
        return TRANSITIONS.getOrDefault(this, Set.of()).contains(target);
    }

    public Set<ReservationStatus> allowedTargets() {
        return TRANSITIONS.getOrDefault(this, Set.of());
    }

    /** Seats are held and the hold deadline applies. */
    public boolean isHoldingSeats() {
        return this == SEATS_HELD || this == PAYMENT_PENDING || this == PAYMENT_UNKNOWN || this == PAYMENT_AUTHORIZED;
    }

    /** No seats delivered and no further forward progress. A late payment must be compensated. */
    public boolean isFailedTerminal() {
        return this == FAILED || this == EXPIRED || this == CANCELLED;
    }

    public static Set<ReservationStatus> expirable() {
        return EnumSet.of(SEATS_HELD, PAYMENT_PENDING, PAYMENT_UNKNOWN, PAYMENT_AUTHORIZED);
    }
}
