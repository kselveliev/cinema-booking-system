package com.cinema.reservation.scheduler;

import com.cinema.reservation.client.PaymentProviderClient;
import com.cinema.reservation.client.ProviderModels.ProviderPayment;
import com.cinema.reservation.client.ProviderModels.ProviderPaymentStatus;
import com.cinema.reservation.client.ProviderResult.Lookup;
import com.cinema.reservation.client.ProviderResult;
import com.cinema.reservation.config.BookingProperties;
import com.cinema.reservation.model.PaymentRow;
import com.cinema.reservation.repository.PaymentRepository;
import com.cinema.reservation.service.BookingSaga;
import com.cinema.reservation.service.PaymentOutcomeApplier;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Resolves uncertainty and runs compensations:
 * <ul>
 *   <li><b>UNKNOWN</b>: look up the payment at the provider by merchant reference, then apply the truth.</li>
 *   <li><b>VOID_PENDING</b>: cancel the authorization (compensation).</li>
 *   <li><b>REFUND_PENDING</b>: refund the capture (compensation). Failures are retried with capped exponential
 *       backoff forever. After {@code reconcile-stuck-after-attempts} the {@code booking.reconciliation.stuck}
 *       gauge alerts a human, but the system keeps trying.</li>
 * </ul>
 * Payments are claimed with a lease (next_reconcile_at pushed forward in the claim), so instances don't collide,
 * and no transaction is open during provider calls.
 */
@Component
public class PaymentReconciler {

    private static final Logger log = LoggerFactory.getLogger(PaymentReconciler.class);
    private static final int BATCH = 20;

    private final PaymentRepository payments;
    private final PaymentProviderClient provider;
    private final PaymentOutcomeApplier applier;
    private final BookingSaga saga;
    private final BookingProperties props;
    private final TransactionTemplate tx;

    public PaymentReconciler(PaymentRepository payments, PaymentProviderClient provider, PaymentOutcomeApplier applier,
                             BookingSaga saga, BookingProperties props, TransactionTemplate tx) {
        this.payments = payments;
        this.provider = provider;
        this.applier = applier;
        this.saga = saga;
        this.props = props;
        this.tx = tx;
    }

    @Scheduled(fixedDelayString = "${booking.jobs.reconcile-interval:5s}")
    public void run() {
        List<PaymentRow> batch = tx.execute(s ->
                payments.claimForReconciliation(BATCH, props.reconcileBaseBackoff(), props.reconcileMaxBackoff()));
        if (batch == null) {
            return;
        }
        for (PaymentRow p : batch) {
            try {
                reconcile(p);
            } catch (RuntimeException e) {
                log.error("Reconciliation failed for reservation {} (attempt {})", p.reservationId(), p.reconcileAttempts(), e);
            }
        }
    }

    void reconcile(PaymentRow p) {
        if (p.reconcileAttempts() >= props.reconcileStuckAfterAttempts()) {
            log.error("Payment for reservation {} stuck in {} after {} attempts: manual review required",
                    p.reservationId(), p.status(), p.reconcileAttempts());
        }
        switch (p.status()) {
            case UNKNOWN -> resolveUnknown(p);
            case VOID_PENDING -> voidAuthorization(p);
            case REFUND_PENDING -> refund(p);
            default -> { } // resolved meanwhile
        }
    }

    private void resolveUnknown(PaymentRow p) {
        Lookup lookup = provider.lookup(p.reservationId().toString());
        switch (lookup) {
            case Lookup.Found found -> {
                log.info("Reconciled reservation {}: provider says {}", p.reservationId(), found.payment().status());
                applier.applyProviderState(p.reservationId(), found.payment(), "reconciliation");
                saga.advance(p.reservationId());
            }
            case Lookup.NotFound nf -> {
                log.info("Reconciled reservation {}: provider has no payment", p.reservationId());
                applier.applyNotFound(p.reservationId());
                saga.advance(p.reservationId());
            }
            case Lookup.Failed f -> log.warn("Status lookup failed for {}: {} (will back off)", p.reservationId(), f.reason());
        }
    }

    private void voidAuthorization(PaymentRow p) {
        PaymentRow target = withProviderId(p);
        if (target == null) {
            return;
        }
        long start = System.nanoTime();
        ProviderResult result = provider.cancel(target);
        applier.recordAttempt(p.reservationId(), "CANCEL", p.idempotencyKey("void"), result, millisSince(start));
        switch (result) {
            case ProviderResult.Success s -> applier.applyProviderState(p.reservationId(), s.payment(), "void");
            // e.g. already captured: re-read the truth and let applyProviderState route to refund
            case ProviderResult.Rejected r -> refreshFromProvider(p);
            default -> log.warn("Void for {} not completed ({}); will retry", p.reservationId(), result);
        }
    }

    private void refund(PaymentRow p) {
        PaymentRow target = withProviderId(p);
        if (target == null) {
            return;
        }
        long start = System.nanoTime();
        ProviderResult result = provider.refund(target);
        applier.recordAttempt(p.reservationId(), "REFUND", p.idempotencyKey("refund"), result, millisSince(start));
        switch (result) {
            case ProviderResult.Success s -> applier.applyProviderState(p.reservationId(), s.payment(), "refund");
            case ProviderResult.Rejected r -> refreshFromProvider(p);
            default -> log.warn("Refund for {} failed ({}); retrying with backoff", p.reservationId(), result);
        }
    }

    /** Compensation needs the provider id. If the original response was lost, find it by merchant reference. */
    private PaymentRow withProviderId(PaymentRow p) {
        if (p.providerPaymentId() != null) {
            return p;
        }
        Lookup lookup = provider.lookup(p.reservationId().toString());
        if (lookup instanceof Lookup.Found found) {
            ProviderPayment pp = found.payment();
            return new PaymentRow(p.id(), p.reservationId(), p.status(), pp.paymentId(), p.amountMinor(), p.currency(),
                    p.reconcileAttempts(), p.lastError());
        }
        if (lookup instanceof Lookup.NotFound) {
            log.info("Nothing to compensate for {}: provider has no payment", p.reservationId());
            applier.applyProviderState(p.reservationId(), new ProviderPayment(null, p.reservationId().toString(),
                    ProviderPaymentStatus.CANCELLED, p.amountMinor(), p.currency()), "compensation lookup");
        }
        return null;
    }

    private void refreshFromProvider(PaymentRow p) {
        if (provider.lookup(p.reservationId().toString()) instanceof Lookup.Found found) {
            applier.applyProviderState(p.reservationId(), found.payment(), "post-rejection lookup");
        }
    }

    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
