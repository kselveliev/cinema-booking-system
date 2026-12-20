package com.cinema.reservation.scheduler;

import com.cinema.reservation.model.PaymentRow;
import com.cinema.reservation.model.PaymentStatus;
import com.cinema.reservation.model.ReservationRow;
import com.cinema.reservation.model.ReservationStatus;
import com.cinema.reservation.repository.PaymentRepository;
import com.cinema.reservation.repository.ReservationRepository;
import com.cinema.reservation.repository.SeatInventoryRepository;
import com.cinema.reservation.service.BookingMetrics;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Releases seats whose hold deadline passed. Safe to run on every instance at the same time: rows are claimed
 * with {@code FOR UPDATE SKIP LOCKED}, every transition is conditional on the current state, and seat release is
 * conditional on ownership ({@code reservation_id = :r AND status = 'HELD'}).
 *
 * <p>PAYMENT_CAPTURED reservations are never expired. Money has been taken, so we either confirm or refund.
 */
@Component
public class HoldExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(HoldExpiryJob.class);
    private static final int BATCH = 100;

    private final ReservationRepository reservations;
    private final SeatInventoryRepository seats;
    private final PaymentRepository payments;
    private final TransactionTemplate tx;
    private final BookingMetrics metrics;

    public HoldExpiryJob(ReservationRepository reservations, SeatInventoryRepository seats, PaymentRepository payments,
                         TransactionTemplate tx, BookingMetrics metrics) {
        this.reservations = reservations;
        this.seats = seats;
        this.payments = payments;
        this.tx = tx;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${booking.jobs.expiry-interval:5s}")
    public void run() {
        int expired;
        do {
            expired = expireBatch();
        } while (expired == BATCH);
    }

    public int expireBatch() {
        Integer count = tx.execute(status -> {
            List<ReservationRow> due = reservations.lockExpiredHolds(BATCH);
            for (ReservationRow r : due) {
                reservations.transitionLocked(r.id(), r.status(), ReservationStatus.EXPIRED, "hold expired");
                int released = seats.releaseHeld(r.id());
                PaymentRow p = payments.lockByReservation(r.id()).orElseThrow();
                switch (p.status()) {
                    case NEW -> payments.transition(p.id(), PaymentStatus.NEW, PaymentStatus.ABANDONED, null, "hold expired", null);
                    case AUTHORIZED -> {
                        // Compensation: void the authorization so the customer's funds are released.
                        payments.transition(p.id(), PaymentStatus.AUTHORIZED, PaymentStatus.VOID_PENDING, null,
                                "hold expired", Duration.ZERO);
                        metrics.compensation("void_on_expiry");
                    }
                    // AUTH_PENDING / CAPTURE_PENDING: a call is in flight; its result handler compensates.
                    // UNKNOWN: the reconciler resolves it and compensates if the money moved.
                    default -> { }
                }
                log.info("Expired reservation {} (was {}), released {} seats", r.id(), r.status(), released);
            }
            return due.size();
        });
        int n = count == null ? 0 : count;
        if (n > 0) {
            metrics.expired(n);
        }
        return n;
    }
}
