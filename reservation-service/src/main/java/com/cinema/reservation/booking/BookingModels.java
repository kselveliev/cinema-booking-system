package com.cinema.reservation.booking;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class BookingModels {
    private BookingModels() {
    }

    /**
     * @param paymentToken an opaque test token from the PSP's client SDK (e.g. {@code tok_visa},
     *                     {@code tok_decline}). Card data never touches this system.
     */
    public record CreateReservationRequest(
            @NotNull UUID screeningId,
            @NotEmpty @Size(max = 10) List<@NotNull UUID> seatIds,
            @Pattern(regexp = "^tok_[a-z0-9_]{1,40}$") String paymentToken) {

        public String tokenOrDefault() {
            return paymentToken == null ? "tok_visa" : paymentToken;
        }
    }

    public record SeatView(UUID seatId, String label, long priceMinor) {
    }

    public record ReservationView(UUID id, String status, UUID screeningId, List<SeatView> seats, long totalMinor,
                                  String currency, Instant heldUntil, String paymentStatus, String failureReason,
                                  Instant createdAt, Instant updatedAt, Instant completedAt) {
    }

    public record CreateResult(ReservationView reservation, boolean replayed) {
    }
}
