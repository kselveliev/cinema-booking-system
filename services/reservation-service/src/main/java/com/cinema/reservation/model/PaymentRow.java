package com.cinema.reservation.model;

import java.util.UUID;

public record PaymentRow(UUID id, UUID reservationId, PaymentStatus status, String providerPaymentId,
                         long amountMinor, String currency, int reconcileAttempts, String lastError) {

    /** Provider idempotency key for an operation. It is derived from the reservation, so it is stable across retries and restarts. */
    public String idempotencyKey(String operation) {
        return reservationId + ":" + operation;
    }
}
