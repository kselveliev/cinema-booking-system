package com.cinema.reservation.service;

import com.cinema.reservation.config.BookingProperties;
import com.cinema.reservation.model.ReservationStatus;
import com.cinema.reservation.repository.OutboxRepository;
import com.cinema.reservation.repository.PaymentRepository;
import com.cinema.reservation.repository.ReservationRepository;
import com.cinema.reservation.repository.SeatInventoryRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Domain metrics. Gauges backed by DB counts are refreshed on a schedule instead of on every Prometheus
 * scrape, so a scrape storm cannot turn into a query storm.
 */
@Component
public class BookingMetrics {

    private static final Logger log = LoggerFactory.getLogger(BookingMetrics.class);

    private final MeterRegistry meters;
    private final SeatInventoryRepository seats;
    private final OutboxRepository outbox;
    private final PaymentRepository payments;
    private final ReservationRepository reservations;
    private final BookingProperties props;

    private final AtomicLong activeHolds = new AtomicLong();
    private final AtomicLong outboxBacklog = new AtomicLong();
    private final AtomicLong outboxDead = new AtomicLong();
    private final AtomicLong reconciliationBacklog = new AtomicLong();
    private final AtomicLong reconciliationStuck = new AtomicLong();
    private final AtomicLong paymentUnknownReservations = new AtomicLong();

    public BookingMetrics(MeterRegistry meters, SeatInventoryRepository seats, OutboxRepository outbox,
                          PaymentRepository payments, ReservationRepository reservations, BookingProperties props) {
        this.meters = meters;
        this.seats = seats;
        this.outbox = outbox;
        this.payments = payments;
        this.reservations = reservations;
        this.props = props;
        Gauge.builder("booking.seat.holds.active", activeHolds, AtomicLong::get)
                .description("Seats currently HELD (not yet booked or released)").register(meters);
        Gauge.builder("booking.outbox.backlog", outboxBacklog, AtomicLong::get)
                .description("Outbox events pending delivery").register(meters);
        Gauge.builder("booking.outbox.dead", outboxDead, AtomicLong::get)
                .description("Outbox events that exhausted retries (dead letters)").register(meters);
        Gauge.builder("booking.reconciliation.backlog", reconciliationBacklog, AtomicLong::get)
                .description("Payments in UNKNOWN / VOID_PENDING / REFUND_PENDING").register(meters);
        Gauge.builder("booking.reconciliation.stuck", reconciliationStuck, AtomicLong::get)
                .description("Payments that failed reconciliation many times (needs a human)").register(meters);
        Gauge.builder("booking.reservations.payment_unknown", paymentUnknownReservations, AtomicLong::get)
                .description("Reservations awaiting payment-outcome resolution").register(meters);
    }

    @Scheduled(fixedDelayString = "${booking.metrics-refresh-interval:10s}")
    public void refresh() {
        try {
            activeHolds.set(seats.countByStatus("HELD"));
            outboxBacklog.set(outbox.countByStatus("PENDING"));
            outboxDead.set(outbox.countByStatus("DEAD"));
            reconciliationBacklog.set(payments.countReconciliationBacklog());
            reconciliationStuck.set(payments.countStuck(props.reconcileStuckAfterAttempts()));
            paymentUnknownReservations.set(reservations.countByStatus(ReservationStatus.PAYMENT_UNKNOWN));
        } catch (RuntimeException e) {
            log.warn("Metric refresh failed: {}", e.toString());
        }
    }

    public void reservationCreated() {
        meters.counter("booking.reservations.created").increment();
    }

    public void seatConflict() {
        meters.counter("booking.reservations.conflicts").increment();
    }

    public void reservationOutcome(String outcome) {
        meters.counter("booking.reservations.outcome", "outcome", outcome).increment();
    }

    public void expired(int count) {
        meters.counter("booking.reservations.outcome", "outcome", "expired").increment(count);
    }

    public void paymentUnknown() {
        meters.counter("booking.payment.unknown.outcomes").increment();
    }

    public void compensation(String type) {
        meters.counter("booking.saga.compensations", "type", type).increment();
    }

    public void sagaRejected() {
        meters.counter("booking.saga.executor.rejections").increment();
    }
}
