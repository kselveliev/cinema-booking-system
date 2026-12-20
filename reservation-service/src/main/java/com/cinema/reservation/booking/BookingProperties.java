package com.cinema.reservation.booking;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Booking and saga timing. All values are externalized; see application.yml for rationale. */
@ConfigurationProperties(prefix = "booking")
public record BookingProperties(
        Duration holdTtl,
        int maxSeatsPerReservation,
        /* do not start authorization unless the hold is valid at least this long */
        Duration authorizeMargin,
        /* do not start capture unless the hold is valid at least this long */
        Duration captureMargin,
        Duration notAttemptedBackoff,
        Duration recoveryLease,
        Duration inFlightStaleAfter,
        Duration idempotencyRetention,
        Duration lockTimeout,
        int deadlockRetries,
        Duration reconcileInitialDelay,
        Duration reconcileBaseBackoff,
        Duration reconcileMaxBackoff,
        int reconcileStuckAfterAttempts) {
}
