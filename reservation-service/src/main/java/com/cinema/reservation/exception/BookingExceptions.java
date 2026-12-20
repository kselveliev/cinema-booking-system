package com.cinema.reservation.exception;

import java.util.UUID;

/** Domain exceptions mapped to RFC 9457 problem types by the web layer. */
public final class BookingExceptions {
    private BookingExceptions() {
    }

    /** 409: a requested seat is not FREE. */
    public static class SeatUnavailableException extends RuntimeException {
        private final UUID seatId;

        public SeatUnavailableException(UUID seatId) {
            super("Seat " + seatId + " is no longer available");
            this.seatId = seatId;
        }

        public UUID seatId() {
            return seatId;
        }
    }

    /** 409: lock_timeout while waiting for a seat another transaction is holding right now. */
    public static class SeatContendedException extends RuntimeException {
        public SeatContendedException(Throwable cause) {
            super("Seat is being reserved by another customer right now", cause);
        }
    }

    /** 422: Idempotency-Key reused with a different request body. */
    public static class IdempotencyKeyReuseException extends RuntimeException {
        public IdempotencyKeyReuseException() {
            super("Idempotency-Key was already used with a different request");
        }
    }

    /** 404: unknown reservation, or one owned by someone else (indistinguishable to avoid leaking existence). */
    public static class ReservationNotFoundException extends RuntimeException {
        public ReservationNotFoundException(UUID id) {
            super("Reservation " + id + " not found");
        }
    }

    /** 422: semantically invalid request (unknown seats, screening started, etc.). */
    public static class InvalidReservationException extends RuntimeException {
        public InvalidReservationException(String message) {
            super(message);
        }
    }

    /** 409: operation not possible in the current state (e.g. cancel while payment is in flight). */
    public static class ReservationStateConflictException extends RuntimeException {
        public ReservationStateConflictException(String message) {
            super(message);
        }
    }

    /** 503: payment provider circuit is open, so we refuse new bookings instead of holding seats we can't sell. */
    public static class PaymentProviderUnavailableException extends RuntimeException {
        public PaymentProviderUnavailableException() {
            super("Payments are temporarily unavailable; please retry shortly");
        }
    }
}
