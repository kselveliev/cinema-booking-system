package com.cinema.common.events;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Event contract published by the reservation service through the transactional outbox and consumed by the
 * notification service. Delivery is at least once, so consumers must deduplicate on {@link #eventId()}.
 *
 * <p>Contains no payment instrument data, by design.
 */
public record BookingEvent(
        UUID eventId,
        String eventType,
        UUID reservationId,
        UUID userId,
        String customerEmail,
        UUID screeningId,
        String movieTitle,
        Instant screeningStartsAt,
        List<String> seatLabels,
        long amountMinor,
        String currency,
        Instant occurredAt) {

    public static final String RESERVATION_COMPLETED = "RESERVATION_COMPLETED";
    public static final String RESERVATION_REFUNDED = "RESERVATION_REFUNDED";
    public static final String RESERVATION_CANCELLED = "RESERVATION_CANCELLED";
}
