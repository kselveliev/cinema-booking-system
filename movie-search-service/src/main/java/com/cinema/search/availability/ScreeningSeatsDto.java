package com.cinema.search.availability;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Seat map shown to users. {@code stale=true} means the reservation service was unavailable and we are serving
 * the last known snapshot. This is safe, because availability is re-checked atomically at reservation time.
 */
public record ScreeningSeatsDto(UUID screeningId, Instant asOf, boolean stale, int availableCount, List<SeatDto> seats) {

    public record SeatDto(UUID seatId, String label, boolean available, long priceMinor, String currency) {
    }

    public ScreeningSeatsDto asStale() {
        return new ScreeningSeatsDto(screeningId, asOf, true, availableCount, seats);
    }
}
