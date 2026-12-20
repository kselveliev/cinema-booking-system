package com.cinema.mockpaymentprovider.dto;

import com.cinema.mockpaymentprovider.model.ProviderPayment;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public final class ApiModels {
    private ApiModels() {
    }

    public record AuthorizeRequest(@NotBlank @Size(max = 100) String merchantReference,
                                   @Positive long amountMinor,
                                   @Pattern(regexp = "^[A-Z]{3}$") String currency,
                                   @Pattern(regexp = "^tok_[a-z0-9_]{1,40}$") String paymentToken) {
    }

    public record PaymentResponse(String paymentId, String merchantReference, String status, long amountMinor,
                                  String currency) {
        public static PaymentResponse of(ProviderPayment p) {
            return new PaymentResponse(p.getId(), p.getMerchantReference(), p.getStatus().name(), p.getAmountMinor(),
                    p.getCurrency());
        }
    }

    public record ErrorResponse(String error, String message) {
    }

    /** Status + JSON body. This is what the idempotency layer stores and replays. */
    public record ApiResult(int status, Object body) {
    }
}
