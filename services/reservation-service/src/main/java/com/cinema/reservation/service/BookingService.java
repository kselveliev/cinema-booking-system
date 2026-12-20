package com.cinema.reservation.service;

import com.cinema.common.events.BookingEvent;
import com.cinema.reservation.client.PaymentProviderClient;
import com.cinema.reservation.config.BookingProperties;
import com.cinema.reservation.dto.BookingModels.CreateReservationRequest;
import com.cinema.reservation.dto.BookingModels.CreateResult;
import com.cinema.reservation.dto.BookingModels.ReservationView;
import com.cinema.reservation.dto.BookingModels.SeatView;
import com.cinema.reservation.exception.BookingExceptions.IdempotencyKeyReuseException;
import com.cinema.reservation.exception.BookingExceptions.InvalidReservationException;
import com.cinema.reservation.exception.BookingExceptions.PaymentProviderUnavailableException;
import com.cinema.reservation.exception.BookingExceptions.ReservationNotFoundException;
import com.cinema.reservation.exception.BookingExceptions.ReservationStateConflictException;
import com.cinema.reservation.exception.BookingExceptions.SeatContendedException;
import com.cinema.reservation.exception.BookingExceptions.SeatUnavailableException;
import com.cinema.reservation.model.PaymentRow;
import com.cinema.reservation.model.PaymentStatus;
import com.cinema.reservation.model.ReservationRow;
import com.cinema.reservation.model.ReservationStatus;
import com.cinema.reservation.repository.IdempotencyRepository;
import com.cinema.reservation.repository.PaymentRepository;
import com.cinema.reservation.repository.ReservationRepository;
import com.cinema.reservation.repository.SeatInventoryRepository.SeatRow;
import com.cinema.reservation.repository.SeatInventoryRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reservation use cases. The seat hold is <b>one short transaction</b>:
 * <ol>
 *   <li>{@code SET LOCAL lock_timeout} bounds how long we queue behind a contended seat;</li>
 *   <li>the idempotency record is inserted first, so concurrent duplicates serialize on its primary key;</li>
 *   <li>the reservation is inserted (PENDING);</li>
 *   <li>seats are held with atomic conditional UPDATEs in a deterministic (sorted) order. Any 0-row update aborts
 *       and rolls back everything (all-or-nothing);</li>
 *   <li>the reservation becomes SEATS_HELD and the payment row is created.</li>
 * </ol>
 * The payment provider is called later, outside this transaction, by the saga.
 */
@Service
public class BookingService {

    private static final Logger log = LoggerFactory.getLogger(BookingService.class);
    private static final String DEADLOCK = "40P01";
    private static final String LOCK_NOT_AVAILABLE = "55P03";

    private final JdbcClient jdbc;
    private final ReservationRepository reservations;
    private final SeatInventoryRepository seats;
    private final PaymentRepository payments;
    private final IdempotencyRepository idempotency;
    private final BookingEventWriter events;
    private final BookingSaga saga;
    private final PaymentProviderClient provider;
    private final BookingProperties props;
    private final TransactionTemplate tx;
    private final BookingMetrics metrics;

    public BookingService(JdbcClient jdbc, ReservationRepository reservations, SeatInventoryRepository seats,
                          PaymentRepository payments, IdempotencyRepository idempotency, BookingEventWriter events,
                          BookingSaga saga, PaymentProviderClient provider, BookingProperties props,
                          @Qualifier("bookingTx") TransactionTemplate tx, BookingMetrics metrics) {
        this.jdbc = jdbc;
        this.reservations = reservations;
        this.seats = seats;
        this.payments = payments;
        this.idempotency = idempotency;
        this.events = events;
        this.saga = saga;
        this.provider = provider;
        this.props = props;
        this.tx = tx;
        this.metrics = metrics;
    }

    private record TxOutcome(UUID reservationId, boolean replayed) {
    }

    public CreateResult create(UUID userId, String idempotencyKey, CreateReservationRequest request) {
        List<UUID> seatIds = request.seatIds().stream().distinct()
                .sorted(Comparator.comparing(UUID::toString)) // deterministic lock order
                .toList();
        if (seatIds.size() != request.seatIds().size()) {
            throw new InvalidReservationException("Duplicate seat ids in request");
        }
        if (seatIds.size() > props.maxSeatsPerReservation()) {
            throw new InvalidReservationException("At most " + props.maxSeatsPerReservation() + " seats per reservation");
        }
        String requestHash = hash(request.screeningId() + "|" + seatIds + "|" + request.tokenOrDefault());

        TxOutcome outcome = null;
        for (int attempt = 1; outcome == null; attempt++) {
            try {
                outcome = tx.execute(status -> holdSeatsTx(userId, idempotencyKey, requestHash, request, seatIds));
            } catch (DataAccessException e) {
                String sqlState = sqlState(e);
                if (LOCK_NOT_AVAILABLE.equals(sqlState)) {
                    metrics.seatConflict();
                    throw new SeatContendedException(e);
                }
                if (DEADLOCK.equals(sqlState) && attempt < props.deadlockRetries()) {
                    log.warn("Deadlock holding seats (attempt {}), retrying", attempt);
                    sleepJitter(attempt);
                    continue;
                }
                throw e;
            } catch (SeatUnavailableException e) {
                metrics.seatConflict();
                throw e;
            }
        }

        if (!outcome.replayed()) {
            metrics.reservationCreated();
            saga.advanceAsync(outcome.reservationId());
        }
        return new CreateResult(view(outcome.reservationId()), outcome.replayed());
    }

    private TxOutcome holdSeatsTx(UUID userId, String key, String requestHash, CreateReservationRequest request,
                                  List<UUID> seatIds) {
        // lock_timeout cannot be a bind parameter; the value comes from trusted configuration as an integer.
        jdbc.sql("SET LOCAL lock_timeout = '" + props.lockTimeout().toMillis() + "ms'").update();

        UUID reservationId = UUID.randomUUID();
        if (!idempotency.insertIfAbsent(userId, key, requestHash, reservationId, props.idempotencyRetention())) {
            IdempotencyRepository.Record existing = idempotency.find(userId, key).orElseThrow();
            if (!existing.requestHash().equals(requestHash)) {
                throw new IdempotencyKeyReuseException();
            }
            return new TxOutcome(existing.reservationId(), true);
        }

        // One round trip for screening existence, "already started" (DB clock) and customer existence.
        record Preconditions(Boolean started, boolean userExists) {
        }
        Preconditions pre = jdbc.sql("""
                        SELECT (SELECT starts_at <= now() FROM screening WHERE id = :s) AS started,
                               EXISTS (SELECT 1 FROM app_user WHERE id = :u) AS user_exists
                        """)
                .param("s", request.screeningId()).param("u", userId)
                .query((rs, i) -> new Preconditions((Boolean) rs.getObject(1), rs.getBoolean(2))).single();
        if (pre.started() == null) {
            throw new InvalidReservationException("Unknown screening " + request.screeningId());
        }
        if (pre.started()) {
            throw new InvalidReservationException("Screening has already started");
        }
        if (!pre.userExists()) {
            throw new InvalidReservationException("Unknown customer account");
        }
        SeatInventoryRepository.SeatValidation validation = seats.validate(request.screeningId(), seatIds);
        if (validation.existing() != seatIds.size() || !validation.singleCurrency()) {
            throw new InvalidReservationException("One or more seats do not exist for this screening");
        }

        Instant heldUntil = reservations.insertPending(reservationId, userId, request.screeningId(), validation.currency(),
                request.tokenOrDefault(), props.holdTtl());
        for (UUID seatId : seatIds) {
            if (seats.holdSeat(request.screeningId(), seatId, reservationId, heldUntil) == 0) {
                throw new SeatUnavailableException(seatId); // rolls back every seat held so far
            }
        }
        long total = 0;
        for (SeatRow seat : seats.seatsOwnedBy(reservationId)) {
            reservations.insertSeat(reservationId, request.screeningId(), seat.seatId(), seat.label(), seat.priceMinor());
            total += seat.priceMinor();
        }
        reservations.setTotal(reservationId, total);
        reservations.transitionLocked(reservationId, ReservationStatus.PENDING, ReservationStatus.SEATS_HELD,
                "seats held");
        reservations.scheduleNextAction(reservationId, props.recoveryLease());
        payments.insertNew(UUID.randomUUID(), reservationId, total, validation.currency());
        return new TxOutcome(reservationId, false);
    }

    public ReservationView get(UUID userId, UUID reservationId) {
        ReservationRow r = reservations.findById(reservationId)
                .filter(row -> row.userId().equals(userId))
                .orElseThrow(() -> new ReservationNotFoundException(reservationId));
        return toView(r);
    }

    public List<ReservationView> listMine(UUID userId) {
        return reservations.findByUser(userId, 20).stream().map(this::toView).toList();
    }

    public List<ReservationRepository.Transition> history(UUID userId, UUID reservationId) {
        get(userId, reservationId); // ownership check
        return reservations.transitions(reservationId);
    }

    /**
     * Cancellation. Before payment: release seats. After completion: release seats and refund asynchronously.
     * While a payment call is in flight: 409, because cancelling then would race the saga.
     */
    public ReservationView cancel(UUID userId, UUID reservationId) {
        tx.executeWithoutResult(status -> {
            ReservationRow r = reservations.lockById(reservationId)
                    .filter(row -> row.userId().equals(userId))
                    .orElseThrow(() -> new ReservationNotFoundException(reservationId));
            switch (r.status()) {
                case SEATS_HELD -> {
                    seats.releaseHeld(reservationId);
                    reservations.transitionLocked(reservationId, ReservationStatus.SEATS_HELD, ReservationStatus.CANCELLED,
                            "cancelled by customer");
                    PaymentRow p = payments.lockByReservation(reservationId).orElseThrow();
                    payments.transition(p.id(), PaymentStatus.NEW, PaymentStatus.ABANDONED, null, "cancelled", null);
                    metrics.reservationOutcome("cancelled");
                }
                case COMPLETED -> {
                    Instant startsAt = jdbc.sql("SELECT starts_at FROM screening WHERE id = :id")
                            .param("id", r.screeningId()).query((rs, i) -> rs.getTimestamp(1).toInstant()).single();
                    if (!startsAt.isAfter(r.dbNow())) {
                        throw new InvalidReservationException("Cannot cancel after the screening has started");
                    }
                    seats.releaseBooked(reservationId);
                    reservations.markSeatsConfirmed(reservationId, false);
                    reservations.transitionLocked(reservationId, ReservationStatus.COMPLETED,
                            ReservationStatus.REFUND_PENDING, "cancelled by customer; refund pending");
                    PaymentRow p = payments.lockByReservation(reservationId).orElseThrow();
                    payments.transition(p.id(), PaymentStatus.CAPTURED, PaymentStatus.REFUND_PENDING, null,
                            "customer cancellation", Duration.ZERO);
                    events.write(reservationId, BookingEvent.RESERVATION_CANCELLED);
                    metrics.reservationOutcome("cancelled");
                }
                case CANCELLED, EXPIRED, FAILED, REFUND_PENDING, REFUNDED -> {
                    // idempotent: already in a terminal or compensating state
                }
                default -> throw new ReservationStateConflictException(
                        "Payment is in progress (" + r.status() + "); retry cancellation shortly");
            }
        });
        return get(userId, reservationId);
    }

    /** Fail fast with 503 when the payment circuit is open, instead of holding seats we cannot sell. */
    public void ensurePaymentsAvailable() {
        if (provider.isCircuitOpen()) {
            throw new PaymentProviderUnavailableException();
        }
    }

    private ReservationView view(UUID reservationId) {
        return toView(reservations.findById(reservationId).orElseThrow());
    }

    private ReservationView toView(ReservationRow r) {
        List<SeatView> seatViews = reservations.seats(r.id()).stream()
                .map(s -> new SeatView(s.seatId(), s.label(), s.priceMinor())).toList();
        String paymentStatus = payments.findByReservation(r.id()).map(p -> p.status().name()).orElse(null);
        return new ReservationView(r.id(), r.status().name(), r.screeningId(), seatViews, r.totalMinor(), r.currency(),
                r.heldUntil(), paymentStatus, r.failureReason(), r.createdAt(), r.updatedAt(), r.completedAt());
    }

    static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    private static void sleepJitter(int attempt) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(10, 50L * attempt));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
