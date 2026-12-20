package com.cinema.reservation.booking;

import com.cinema.reservation.domain.ReservationStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Snapshot of a reservation row. {@code dbNow} is the database clock at read time. Hold deadlines are always
 * compared against the database clock, never the JVM clock, so instances with skewed clocks agree.
 */
public record ReservationRow(
        UUID id,
        UUID userId,
        UUID screeningId,
        ReservationStatus status,
        long totalMinor,
        String currency,
        String paymentToken,
        Instant heldUntil,
        String failureReason,
        Instant createdAt,
        Instant updatedAt,
        Instant completedAt,
        Instant dbNow) {

    /** True if the hold is still valid for at least {@code margin}: enough time to finish a provider call. */
    public boolean holdValidFor(Duration margin) {
        return heldUntil.isAfter(dbNow.plus(margin));
    }
}
