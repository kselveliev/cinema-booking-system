package com.cinema.mockpaymentprovider.service;

import com.cinema.mockpaymentprovider.dto.ApiModels.ApiResult;
import com.cinema.mockpaymentprovider.dto.ApiModels.AuthorizeRequest;
import com.cinema.mockpaymentprovider.dto.ApiModels.ErrorResponse;
import com.cinema.mockpaymentprovider.dto.ApiModels.PaymentResponse;
import com.cinema.mockpaymentprovider.model.FailureMode;
import com.cinema.mockpaymentprovider.model.ProviderPayment.Status;
import com.cinema.mockpaymentprovider.model.ProviderPayment;
import com.cinema.mockpaymentprovider.repository.ProviderPaymentRepository;
import com.cinema.mockpaymentprovider.service.FailureInjector.Operation;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * Payment state machine of the fake PSP. Runs inside the idempotency layer's transaction, and every state change
 * enqueues a webhook in the same transaction (provider-side outbox).
 *
 * <pre>
 * PENDING ──► AUTHORIZED ──► CAPTURED ──► REFUNDED
 *    │            │
 *    ▼            ▼
 * DECLINED    CANCELLED
 * </pre>
 */
@Service
public class PaymentService {

    private static final String ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ProviderPaymentRepository payments;
    private final WebhookOutbox webhooks;
    private final FailureInjector failures;
    private final Clock clock;
    private final MeterRegistry meters;

    public PaymentService(ProviderPaymentRepository payments, WebhookOutbox webhooks, FailureInjector failures,
                          Clock clock, MeterRegistry meters) {
        this.payments = payments;
        this.webhooks = webhooks;
        this.failures = failures;
        this.clock = clock;
        this.meters = meters;
    }

    public ApiResult authorize(AuthorizeRequest request) {
        Optional<ProviderPayment> existing = payments.findByMerchantReference(request.merchantReference());
        if (existing.isPresent()) {
            // Defense in depth against double charging: one payment per merchant reference, even with a new key.
            ProviderPayment p = existing.get();
            if (p.getAmountMinor() != request.amountMinor() || !p.getCurrency().equals(request.currency())) {
                return new ApiResult(409, new ErrorResponse("duplicate_reference", "Reference already used"));
            }
            return new ApiResult(p.getStatus() == Status.DECLINED ? 402 : 200, PaymentResponse.of(p));
        }
        ProviderPayment p = new ProviderPayment(newId(), request.merchantReference(), request.amountMinor(),
                request.currency(), Status.AUTHORIZED, clock.instant());
        if ("tok_decline".equals(request.paymentToken()) || failures.isActive(FailureMode.DECLINE_ALL, Operation.AUTHORIZE)) {
            p.decline("card_declined", clock.instant());
            payments.saveAndFlush(p); // flush before the JDBC webhook insert (FK)
            webhooks.enqueue(p, "payment.declined");
            count("authorize", "declined");
            return new ApiResult(402, new ErrorResponse("card_declined", "The card was declined"));
        }
        if (failures.isActive(FailureMode.DELAYED_CONFIRMATION, Operation.AUTHORIZE)) {
            p.transitionTo(Status.PENDING, clock.instant());
            p.confirmAt(clock.instant().plus(Duration.ofMillis(Math.max(failures.delayMs(), 3_000))));
            payments.saveAndFlush(p); // flush before the JDBC webhook insert (FK)
            count("authorize", "pending");
            return new ApiResult(202, PaymentResponse.of(p));
        }
        payments.saveAndFlush(p);
        webhooks.enqueue(p, "payment.authorized");
        count("authorize", "authorized");
        return new ApiResult(201, PaymentResponse.of(p));
    }

    public ApiResult capture(String paymentId) {
        return mutate(paymentId, "capture", Status.AUTHORIZED, Status.CAPTURED, "payment.captured");
    }

    public ApiResult cancel(String paymentId) {
        ProviderPayment p = payments.lockById(paymentId).orElse(null);
        if (p != null && p.getStatus() == Status.PENDING) {
            p.transitionTo(Status.CANCELLED, clock.instant());
            webhooks.enqueue(p, "payment.cancelled");
            return new ApiResult(200, PaymentResponse.of(p));
        }
        return mutate(paymentId, "cancel", Status.AUTHORIZED, Status.CANCELLED, "payment.cancelled");
    }

    public ApiResult refund(String paymentId) {
        return mutate(paymentId, "refund", Status.CAPTURED, Status.REFUNDED, "payment.refunded");
    }

    public ApiResult get(String paymentId) {
        return payments.findById(paymentId).map(p -> new ApiResult(200, PaymentResponse.of(p)))
                .orElseGet(() -> notFound());
    }

    public ApiResult findByReference(String reference) {
        return payments.findByMerchantReference(reference).map(p -> new ApiResult(200, PaymentResponse.of(p)))
                .orElseGet(() -> notFound());
    }

    /** Delayed-confirmation mode: finalize PENDING authorizations and notify via webhook. */
    public int confirmDuePending() {
        int n = 0;
        for (ProviderPayment p : payments.findDueConfirmations(clock.instant())) {
            p.transitionTo(Status.AUTHORIZED, clock.instant());
            webhooks.enqueue(p, "payment.authorized");
            n++;
        }
        return n;
    }

    private ApiResult mutate(String paymentId, String op, Status from, Status to, String eventType) {
        ProviderPayment p = payments.lockById(paymentId).orElse(null);
        if (p == null) {
            return notFound();
        }
        if (p.getStatus() == to) {
            return new ApiResult(200, PaymentResponse.of(p)); // already done: idempotent by state
        }
        if (p.getStatus() != from) {
            count(op, "invalid_state");
            return new ApiResult(409, new ErrorResponse("invalid_state",
                    "Cannot " + op + " a payment in status " + p.getStatus()));
        }
        p.transitionTo(to, clock.instant());
        webhooks.enqueue(p, eventType);
        count(op, "ok");
        return new ApiResult(200, PaymentResponse.of(p));
    }

    private static ApiResult notFound() {
        return new ApiResult(404, new ErrorResponse("not_found", "No such payment"));
    }

    private void count(String op, String result) {
        meters.counter("provider.operations", "operation", op, "result", result).increment();
    }

    private static String newId() {
        StringBuilder sb = new StringBuilder("pay_");
        for (int i = 0; i < 20; i++) {
            sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }
}
