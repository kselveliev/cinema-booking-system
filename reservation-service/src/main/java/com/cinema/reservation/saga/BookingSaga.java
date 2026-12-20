package com.cinema.reservation.saga;

import com.cinema.reservation.booking.ReservationRepository;
import com.cinema.reservation.booking.ReservationRow;
import com.cinema.reservation.metrics.BookingMetrics;
import com.cinema.reservation.payment.PaymentProviderClient;
import com.cinema.reservation.payment.ProviderResult;
import java.util.UUID;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.stereotype.Component;

/**
 * Orchestration-based booking saga. {@link #advance} is <b>idempotent and re-entrant</b>: it reads the persisted
 * state and performs the next step. It can therefore be called after creation, by the recovery job after a crash,
 * after a webhook, or after reconciliation, and it never repeats a completed step.
 *
 * <pre>
 *  step            local tx (claim)                       remote call (no tx)         local tx (apply)
 *  authorize       SEATS_HELD→PAYMENT_PENDING             POST /authorizations        →AUTHORIZED | FAILED | UNKNOWN
 *  capture         payment AUTHORIZED→CAPTURE_PENDING      POST /{id}/capture          →PAYMENT_CAPTURED | FAILED+void | UNKNOWN
 *  confirm         seats HELD→BOOKED, COMPLETED, outbox   none                         n/a
 * </pre>
 */
@Component
public class BookingSaga {

    private static final Logger log = LoggerFactory.getLogger(BookingSaga.class);
    private static final int MAX_STEPS = 6;

    private final ReservationRepository reservations;
    private final PaymentOutcomeApplier applier;
    private final PaymentProviderClient provider;
    private final Executor sagaExecutor;
    private final BookingMetrics metrics;

    public BookingSaga(ReservationRepository reservations, PaymentOutcomeApplier applier, PaymentProviderClient provider,
                       @Qualifier("sagaExecutor") Executor sagaExecutor, BookingMetrics metrics) {
        this.reservations = reservations;
        this.applier = applier;
        this.provider = provider;
        this.sagaExecutor = sagaExecutor;
        this.metrics = metrics;
    }

    /**
     * Schedules {@link #advance} on the bounded saga executor. If the executor is saturated (back-pressure),
     * the task is dropped. That is safe because the reservation stays due and the recovery job picks it up.
     */
    public void advanceAsync(UUID reservationId) {
        String correlationId = MDC.get("correlationId");
        try {
            sagaExecutor.execute(() -> {
                if (correlationId != null) {
                    MDC.put("correlationId", correlationId);
                }
                try {
                    advance(reservationId);
                } catch (RuntimeException e) {
                    log.error("Saga step failed for {}; recovery job will retry", reservationId, e);
                } finally {
                    MDC.remove("correlationId");
                }
            });
        } catch (TaskRejectedException e) {
            metrics.sagaRejected();
            log.warn("Saga executor saturated; reservation {} deferred to recovery job", reservationId);
        }
    }

    public void advance(UUID reservationId) {
        for (int step = 0; step < MAX_STEPS; step++) {
            ReservationRow r = reservations.findById(reservationId).orElse(null);
            if (r == null) {
                return;
            }
            boolean progressed = switch (r.status()) {
                case SEATS_HELD -> authorize(reservationId);
                case PAYMENT_AUTHORIZED -> capture(reservationId);
                case PAYMENT_CAPTURED -> {
                    applier.confirm(reservationId);
                    yield true;
                }
                default -> false; // terminal, or waiting for reconciler/webhook
            };
            if (!progressed) {
                return;
            }
        }
    }

    private boolean authorize(UUID reservationId) {
        PaymentOutcomeApplier.Claim claim = applier.claimAuthorization(reservationId);
        if (claim == null) {
            return false;
        }
        long start = System.nanoTime();
        ProviderResult result = provider.authorize(claim.payment(), claim.paymentToken());
        applier.applyAuthorizeResult(reservationId, result, (System.nanoTime() - start) / 1_000_000);
        return !(result instanceof ProviderResult.NotAttempted);
    }

    private boolean capture(UUID reservationId) {
        PaymentOutcomeApplier.Claim claim = applier.claimCapture(reservationId);
        if (claim == null) {
            return false;
        }
        long start = System.nanoTime();
        ProviderResult result = provider.capture(claim.payment());
        applier.applyCaptureResult(reservationId, result, (System.nanoTime() - start) / 1_000_000);
        return !(result instanceof ProviderResult.NotAttempted);
    }
}
