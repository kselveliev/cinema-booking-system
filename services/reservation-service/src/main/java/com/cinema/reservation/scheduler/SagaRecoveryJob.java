package com.cinema.reservation.scheduler;

import com.cinema.reservation.config.BookingProperties;
import com.cinema.reservation.model.PaymentRow;
import com.cinema.reservation.model.PaymentStatus;
import com.cinema.reservation.model.ReservationRow;
import com.cinema.reservation.model.ReservationStatus;
import com.cinema.reservation.repository.PaymentRepository;
import com.cinema.reservation.repository.ReservationRepository;
import com.cinema.reservation.service.BookingSaga;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Makes the saga survive restarts. The in-process {@code advanceAsync} after each step is only an optimization.
 * This job is the guarantee:
 * <ol>
 *   <li>re-drives reservations whose next step is due (SEATS_HELD, PAYMENT_AUTHORIZED, PAYMENT_CAPTURED);</li>
 *   <li>detects provider calls "in flight" for longer than any call can take (the caller crashed) and moves them
 *       to UNKNOWN, because the request may have reached the provider. The reconciler takes over from there.</li>
 * </ol>
 */
@Component
public class SagaRecoveryJob {

    private static final Logger log = LoggerFactory.getLogger(SagaRecoveryJob.class);
    private static final int BATCH = 50;

    private final ReservationRepository reservations;
    private final PaymentRepository payments;
    private final BookingSaga saga;
    private final BookingProperties props;
    private final TransactionTemplate tx;

    public SagaRecoveryJob(ReservationRepository reservations, PaymentRepository payments, BookingSaga saga,
                           BookingProperties props, TransactionTemplate tx) {
        this.reservations = reservations;
        this.payments = payments;
        this.saga = saga;
        this.props = props;
        this.tx = tx;
    }

    @Scheduled(fixedDelayString = "${booking.jobs.recovery-interval:5s}")
    public void run() {
        recoverStaleInFlightCalls();
        List<UUID> due = tx.execute(s -> reservations.claimDueForRecovery(BATCH, props.recoveryLease()));
        if (due != null) {
            due.forEach(saga::advanceAsync);
        }
    }

    public void recoverStaleInFlightCalls() {
        for (UUID reservationId : payments.findStaleInFlight(props.inFlightStaleAfter(), BATCH)) {
            tx.executeWithoutResult(s -> {
                ReservationRow r = reservations.lockById(reservationId).orElseThrow();
                PaymentRow p = payments.lockByReservation(reservationId).orElseThrow();
                if (!payments.isStaleInFlight(p.id(), props.inFlightStaleAfter())) {
                    return; // resolved meanwhile
                }
                payments.transition(p.id(), p.status(), PaymentStatus.UNKNOWN, null,
                        "in-flight " + p.status() + " abandoned (instance crash?)", props.reconcileInitialDelay());
                if (r.status() == ReservationStatus.PAYMENT_PENDING || r.status() == ReservationStatus.PAYMENT_AUTHORIZED) {
                    reservations.transitionLocked(reservationId, r.status(), ReservationStatus.PAYMENT_UNKNOWN,
                            "provider call outcome lost; reconciling");
                }
                log.warn("Recovered stale in-flight {} for reservation {} -> UNKNOWN", p.status(), reservationId);
            });
        }
    }
}
