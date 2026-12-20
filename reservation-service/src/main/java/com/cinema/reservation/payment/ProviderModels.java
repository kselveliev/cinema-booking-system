package com.cinema.reservation.payment;

/** Wire models of the payment provider API (see mock-payment-provider). */
public final class ProviderModels {
    private ProviderModels() {
    }

    public enum ProviderPaymentStatus { PENDING, AUTHORIZED, CAPTURED, DECLINED, CANCELLED, REFUNDED }

    public record ProviderPayment(String paymentId, String merchantReference, ProviderPaymentStatus status,
                                  long amountMinor, String currency) {
    }

    public record AuthorizeRequest(String merchantReference, long amountMinor, String currency, String paymentToken) {
    }

    public record ProviderError(String error, String message) {
    }
}
