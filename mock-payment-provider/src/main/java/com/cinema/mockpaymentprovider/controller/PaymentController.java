package com.cinema.mockpaymentprovider.controller;

import com.cinema.mockpaymentprovider.dto.ApiModels.ApiResult;
import com.cinema.mockpaymentprovider.dto.ApiModels.AuthorizeRequest;
import com.cinema.mockpaymentprovider.service.FailureInjector.Operation;
import com.cinema.mockpaymentprovider.service.FailureInjector;
import com.cinema.mockpaymentprovider.service.IdempotencyLayer;
import com.cinema.mockpaymentprovider.service.PaymentService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Public PSP-style API. Mutations require an Idempotency-Key. Authentication: Bearer API key. */
@RestController
@RequestMapping("/v1/payments")
@Validated
@Tag(name = "Payments (mock PSP)")
public class PaymentController {

    private static final String KEY_PATTERN = "^[A-Za-z0-9:_-]{8,200}$";

    private final PaymentService payments;
    private final IdempotencyLayer idempotency;
    private final FailureInjector failures;

    public PaymentController(PaymentService payments, IdempotencyLayer idempotency, FailureInjector failures) {
        this.payments = payments;
        this.idempotency = idempotency;
        this.failures = failures;
    }

    @PostMapping("/authorizations")
    public ResponseEntity<Object> authorize(@RequestHeader("Idempotency-Key") @Pattern(regexp = KEY_PATTERN) String key,
                                            @Valid @RequestBody AuthorizeRequest request) {
        String hash = sha256(request.merchantReference() + "|" + request.amountMinor() + "|" + request.currency()
                + "|" + request.paymentToken());
        return respond(failures.around(Operation.AUTHORIZE,
                () -> idempotency.execute(key, "AUTHORIZE", hash, () -> payments.authorize(request))));
    }

    @PostMapping("/{paymentId}/capture")
    public ResponseEntity<Object> capture(@RequestHeader("Idempotency-Key") @Pattern(regexp = KEY_PATTERN) String key,
                                          @PathVariable String paymentId) {
        return respond(failures.around(Operation.CAPTURE,
                () -> idempotency.execute(key, "CAPTURE", sha256(paymentId), () -> payments.capture(paymentId))));
    }

    @PostMapping("/{paymentId}/cancel")
    public ResponseEntity<Object> cancel(@RequestHeader("Idempotency-Key") @Pattern(regexp = KEY_PATTERN) String key,
                                         @PathVariable String paymentId) {
        return respond(failures.around(Operation.CANCEL,
                () -> idempotency.execute(key, "CANCEL", sha256(paymentId), () -> payments.cancel(paymentId))));
    }

    @PostMapping("/{paymentId}/refunds")
    public ResponseEntity<Object> refund(@RequestHeader("Idempotency-Key") @Pattern(regexp = KEY_PATTERN) String key,
                                         @PathVariable String paymentId) {
        return respond(failures.around(Operation.REFUND,
                () -> idempotency.execute(key, "REFUND", sha256(paymentId), () -> payments.refund(paymentId))));
    }

    @GetMapping("/{paymentId}")
    public ResponseEntity<Object> get(@PathVariable String paymentId) {
        return respond(failures.around(Operation.STATUS, () -> payments.get(paymentId)));
    }

    /** Status lookup by merchant reference: lets merchants reconcile even when they never received our payment id. */
    @GetMapping
    public ResponseEntity<Object> findByReference(@RequestParam String merchantReference) {
        return respond(failures.around(Operation.STATUS, () -> payments.findByReference(merchantReference)));
    }

    private static ResponseEntity<Object> respond(ApiResult result) {
        return ResponseEntity.status(result.status()).body(result.body());
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
