package com.cinema.reservation.saga;

import static com.cinema.reservation.domain.PaymentStatus.ABANDONED;
import static com.cinema.reservation.domain.PaymentStatus.AUTHORIZED;
import static com.cinema.reservation.domain.PaymentStatus.AUTH_PENDING;
import static com.cinema.reservation.domain.PaymentStatus.CAPTURED;
import static com.cinema.reservation.domain.PaymentStatus.CAPTURE_PENDING;
import static com.cinema.reservation.domain.PaymentStatus.DECLINED;
import static com.cinema.reservation.domain.PaymentStatus.NEW;
import static com.cinema.reservation.domain.PaymentStatus.REFUNDED;
import static com.cinema.reservation.domain.PaymentStatus.REFUND_PENDING;
import static com.cinema.reservation.domain.PaymentStatus.UNKNOWN;
import static com.cinema.reservation.domain.PaymentStatus.VOIDED;
import static com.cinema.reservation.domain.PaymentStatus.VOID_PENDING;

import com.cinema.common.events.BookingEvent;
import com.cinema.reservation.booking.BookingProperties;
import com.cinema.reservation.booking.ReservationRepository;
import com.cinema.reservation.booking.ReservationRow;
import com.cinema.reservation.domain.PaymentStatus;
import com.cinema.reservation.domain.ReservationStatus;
import com.cinema.reservation.inventory.SeatInventoryRepository;
import com.cinema.reservation.metrics.BookingMetrics;
import com.cinema.reservation.outbox.BookingEventWriter;
import com.cinema.reservation.payment.PaymentRepository;
import com.cinema.reservation.payment.PaymentRow;
import com.cinema.reservation.payment.ProviderModels.ProviderPayment;
import com.cinema.reservation.payment.ProviderResult;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies payment facts to reservation state. Every public method is <b>one short local transaction with no
 * network I/O</b>. It locks the reservation row, then the payment row (always in that order), decides, and
 * writes conditional transitions.
 *
 * <p>Facts arrive from three directions: the saga's own calls, the reconciler's status lookups, and provider
 * webhooks. All of them funnel into {@link #applyProviderState}, so ordering and duplicates are handled in one
 * place. Payment transitions are monotonic: a stale or duplicate fact that would move the payment
 * "backwards" is ignored.
 */
@Component
public class PaymentOutcomeApplier {

    private static final Logger log = LoggerFactory.getLogger(PaymentOutcomeApplier.class);
    private static final Set<ReservationStatus> AWAITING_PAYMENT =
            EnumSet.of(ReservationStatus.PAYMENT_PENDING, ReservationStatus.PAYMENT_UNKNOWN);
    private static final Set<ReservationStatus> PAYMENT_IN_PROGRESS = EnumSet.of(ReservationStatus.PAYMENT_PENDING,
            ReservationStatus.PAYMENT_UNKNOWN, ReservationStatus.PAYMENT_AUTHORIZED);

    private final ReservationRepository reservations;
    private final PaymentRepository payments;
    private final SeatInventoryRepository seats;
    private final BookingEventWriter events;
    private final BookingProperties props;
    private final BookingMetrics metrics;

    public PaymentOutcomeApplier(ReservationRepository reservations, PaymentRepository payments,
                                 SeatInventoryRepository seats, BookingEventWriter events, BookingProperties props,
                                 BookingMetrics metrics) {
        this.reservations = reservations;
        this.payments = payments;
        this.seats = seats;
        this.events = events;
        this.props = props;
        this.metrics = metrics;
    }

    // ---------------------------------------------------------------- saga step claims

    /** Claims the authorization step: SEATS_HELD -> PAYMENT_PENDING and NEW -> AUTH_PENDING. Null if not claimable. */
    @Transactional
    public Claim claimAuthorization(UUID reservationId) {
        ReservationRow r = reservations.lockById(reservationId).orElse(null);
        if (r == null || r.status() != ReservationStatus.SEATS_HELD) {
            return null;
        }
        if (!r.holdValidFor(props.authorizeMargin())) {
            return null; // too close to expiry to start paying; the expiry job releases the seats
        }
        PaymentRow p = payments.lockByReservation(reservationId).orElseThrow();
        if (p.status() != NEW) {
            return null;
        }
        reservations.transitionLocked(reservationId, ReservationStatus.SEATS_HELD, ReservationStatus.PAYMENT_PENDING,
                "authorization started");
        payments.transition(p.id(), NEW, AUTH_PENDING, null, null, null);
        return new Claim(p, r.paymentToken());
    }

    /** Claims the capture step: payment AUTHORIZED -> CAPTURE_PENDING, if the hold leaves enough time. */
    @Transactional
    public Claim claimCapture(UUID reservationId) {
        ReservationRow r = reservations.lockById(reservationId).orElse(null);
        if (r == null || r.status() != ReservationStatus.PAYMENT_AUTHORIZED || !r.holdValidFor(props.captureMargin())) {
            return null;
        }
        PaymentRow p = payments.lockByReservation(reservationId).orElseThrow();
        if (p.status() != AUTHORIZED) {
            return null;
        }
        payments.transition(p.id(), AUTHORIZED, CAPTURE_PENDING, null, null, null);
        return new Claim(p, r.paymentToken());
    }

    public record Claim(PaymentRow payment, String paymentToken) {
    }

    // ---------------------------------------------------------------- results of the saga's own calls

    @Transactional
    public void applyAuthorizeResult(UUID reservationId, ProviderResult result, long durationMs) {
        ReservationRow r = reservations.lockById(reservationId).orElseThrow();
        PaymentRow p = payments.lockByReservation(reservationId).orElseThrow();
        record(p, "AUTHORIZE", p.idempotencyKey("auth"), result, durationMs);
        if (p.status() != AUTH_PENDING) {
            log.info("Authorize result for {} ignored: payment already {} (webhook or reconciler got there first)",
                    reservationId, p.status());
            return;
        }
        switch (result) {
            case ProviderResult.Success s -> applyProviderStateLocked(r, p, s.payment(), "authorize response");
            case ProviderResult.Declined d -> fail(r, p, DECLINED, "payment declined: " + d.code());
            case ProviderResult.Rejected rej -> fail(r, p, DECLINED, "payment rejected: " + rej.code());
            case ProviderResult.NotAttempted n -> {
                if (r.status() == ReservationStatus.PAYMENT_PENDING) {
                    payments.transition(p.id(), AUTH_PENDING, NEW, null, n.reason(), null);
                    reservations.transitionLocked(reservationId, ReservationStatus.PAYMENT_PENDING,
                            ReservationStatus.SEATS_HELD, "payment not attempted: " + n.reason());
                    reservations.scheduleNextAction(reservationId, props.notAttemptedBackoff());
                } else {
                    payments.transition(p.id(), AUTH_PENDING, ABANDONED, null, n.reason(), null);
                }
            }
            case ProviderResult.Unknown u -> {
                payments.transition(p.id(), AUTH_PENDING, UNKNOWN, null, u.reason(), props.reconcileInitialDelay());
                if (r.status() == ReservationStatus.PAYMENT_PENDING) {
                    reservations.transitionLocked(reservationId, ReservationStatus.PAYMENT_PENDING,
                            ReservationStatus.PAYMENT_UNKNOWN, "authorization outcome unknown: " + u.reason());
                }
                metrics.paymentUnknown();
            }
        }
    }

    @Transactional
    public void applyCaptureResult(UUID reservationId, ProviderResult result, long durationMs) {
        ReservationRow r = reservations.lockById(reservationId).orElseThrow();
        PaymentRow p = payments.lockByReservation(reservationId).orElseThrow();
        record(p, "CAPTURE", p.idempotencyKey("capture"), result, durationMs);
        if (p.status() != CAPTURE_PENDING) {
            log.info("Capture result for {} ignored: payment already {}", reservationId, p.status());
            return;
        }
        switch (result) {
            case ProviderResult.Success s -> applyProviderStateLocked(r, p, s.payment(), "capture response");
            case ProviderResult.Declined d -> failAfterAuthorization(r, p, "capture declined: " + d.code());
            case ProviderResult.Rejected rej -> failAfterAuthorization(r, p, "capture rejected: " + rej.code());
            case ProviderResult.NotAttempted n -> {
                payments.transition(p.id(), CAPTURE_PENDING, AUTHORIZED, null, n.reason(), null);
                reservations.scheduleNextAction(reservationId, props.notAttemptedBackoff());
            }
            case ProviderResult.Unknown u -> {
                payments.transition(p.id(), CAPTURE_PENDING, UNKNOWN, null, u.reason(), props.reconcileInitialDelay());
                if (r.status() == ReservationStatus.PAYMENT_AUTHORIZED) {
                    reservations.transitionLocked(reservationId, ReservationStatus.PAYMENT_AUTHORIZED,
                            ReservationStatus.PAYMENT_UNKNOWN, "capture outcome unknown: " + u.reason());
                }
                metrics.paymentUnknown();
            }
        }
    }

    // ---------------------------------------------------------------- confirmation

    /**
     * Final step: seats HELD -> BOOKED, reservation COMPLETED and outbox event, atomically.
     * If seats are no longer ours (should be impossible while PAYMENT_CAPTURED, but we never assume), refund.
     */
    @Transactional
    public void confirm(UUID reservationId) {
        ReservationRow r = reservations.lockById(reservationId).orElseThrow();
        if (r.status() != ReservationStatus.PAYMENT_CAPTURED) {
            return;
        }
        int expected = reservations.seats(reservationId).size();
        int confirmed = seats.confirm(reservationId);
        if (confirmed == expected) {
            reservations.markSeatsConfirmed(reservationId, true);
            reservations.transitionLocked(reservationId, ReservationStatus.PAYMENT_CAPTURED, ReservationStatus.COMPLETED,
                    "seats confirmed");
            events.write(reservationId, BookingEvent.RESERVATION_COMPLETED);
            metrics.reservationOutcome("completed");
            return;
        }
        log.error("Reservation {} captured but only {}/{} seats still held; refunding", reservationId, confirmed, expected);
        seats.releaseHeld(reservationId);
        seats.releaseBooked(reservationId);
        reservations.transitionLocked(reservationId, ReservationStatus.PAYMENT_CAPTURED, ReservationStatus.REFUND_PENDING,
                "seats lost after capture");
        PaymentRow p = payments.lockByReservation(reservationId).orElseThrow();
        payments.transition(p.id(), CAPTURED, REFUND_PENDING, null, "seats lost after capture", Duration.ZERO);
    }

    // ---------------------------------------------------------------- facts from reconciler / webhooks

    @Transactional
    public void applyProviderState(UUID reservationId, ProviderPayment snapshot, String source) {
        ReservationRow r = reservations.lockById(reservationId).orElse(null);
        if (r == null) {
            log.warn("Provider fact from {} for unknown reservation {}; ignoring", source, reservationId);
            return;
        }
        PaymentRow p = payments.lockByReservation(reservationId).orElseThrow();
        applyProviderStateLocked(r, p, snapshot, source);
    }

    /** The provider has no record of this payment (an authorize that never arrived). */
    @Transactional
    public void applyNotFound(UUID reservationId) {
        ReservationRow r = reservations.lockById(reservationId).orElseThrow();
        PaymentRow p = payments.lockByReservation(reservationId).orElseThrow();
        if (p.status() != UNKNOWN) {
            return;
        }
        if (r.status() == ReservationStatus.PAYMENT_UNKNOWN && r.holdValidFor(props.authorizeMargin())) {
            // Safe to try again: same idempotency key, so a late-arriving original cannot double charge.
            payments.transition(p.id(), UNKNOWN, NEW, null, "not found at provider; retrying", null);
            reservations.transitionLocked(r.id(), ReservationStatus.PAYMENT_UNKNOWN, ReservationStatus.SEATS_HELD,
                    "payment not found at provider; retrying authorization");
            reservations.scheduleNextAction(r.id(), Duration.ZERO);
        } else {
            payments.transition(p.id(), UNKNOWN, ABANDONED, null, "not found at provider", null);
        }
    }

    @Transactional
    public void applyVoidRejected(UUID reservationId, String reason) {
        PaymentRow p = payments.lockByReservation(reservationId).orElseThrow();
        log.warn("Void of reservation {} rejected ({}); will re-check provider state", reservationId, reason);
        payments.recordAttempt(p.id(), "CANCEL", p.idempotencyKey("void"), "REJECTED", null, reason, 0);
    }

    @Transactional
    public void recordAttempt(UUID reservationId, String operation, String key, ProviderResult result, long durationMs) {
        payments.findByReservation(reservationId).ifPresent(p -> record(p, operation, key, result, durationMs));
    }

    void applyProviderStateLocked(ReservationRow r, PaymentRow p, ProviderPayment snapshot, String source) {
        UUID rid = r.id();
        String pid = snapshot.paymentId();
        switch (snapshot.status()) {
            case PENDING -> {
                if (p.status() == AUTH_PENDING) {
                    payments.transition(p.id(), AUTH_PENDING, UNKNOWN, pid, "provider confirmation pending",
                            props.reconcileInitialDelay());
                    if (r.status() == ReservationStatus.PAYMENT_PENDING) {
                        reservations.transitionLocked(rid, ReservationStatus.PAYMENT_PENDING,
                                ReservationStatus.PAYMENT_UNKNOWN, "awaiting provider confirmation");
                    }
                }
            }
            case AUTHORIZED -> {
                if (!p.status().canTransitionTo(AUTHORIZED) || p.status() == CAPTURE_PENDING) {
                    log.debug("Ignoring stale AUTHORIZED from {} for {} (payment {})", source, rid, p.status());
                    return;
                }
                payments.transition(p.id(), p.status(), AUTHORIZED, pid, null, null);
                if (AWAITING_PAYMENT.contains(r.status())) {
                    reservations.transitionLocked(rid, r.status(), ReservationStatus.PAYMENT_AUTHORIZED,
                            "payment authorized (" + source + ")");
                    reservations.scheduleNextAction(rid, props.recoveryLease());
                } else if (r.status().isFailedTerminal()) {
                    // Compensation: authorization arrived after the reservation died -> release the funds.
                    payments.transition(p.id(), AUTHORIZED, VOID_PENDING, pid, "authorized after reservation " + r.status(),
                            Duration.ZERO);
                    metrics.compensation("void_late_authorization");
                }
            }
            case CAPTURED -> {
                if (p.status() == CAPTURED || p.status() == REFUND_PENDING || p.status() == REFUNDED) {
                    return; // duplicate
                }
                PaymentStatus capturedState = p.status() == VOID_PENDING ? REFUND_PENDING : CAPTURED;
                if (!p.status().canTransitionTo(capturedState)) {
                    log.error("CAPTURED fact from {} for {} conflicts with payment state {}; needs investigation",
                            source, rid, p.status());
                    return;
                }
                payments.transition(p.id(), p.status(), capturedState, pid, null,
                        capturedState == REFUND_PENDING ? Duration.ZERO : null);
                if (PAYMENT_IN_PROGRESS.contains(r.status()) && capturedState == CAPTURED) {
                    reservations.transitionLocked(rid, r.status(), ReservationStatus.PAYMENT_CAPTURED,
                            "payment captured (" + source + ")");
                    reservations.scheduleNextAction(rid, props.recoveryLease());
                } else if (r.status().isFailedTerminal()) {
                    // Compensation: money taken after the seats were released -> refund.
                    reservations.transitionLocked(rid, r.status(), ReservationStatus.REFUND_PENDING,
                            "captured after reservation " + r.status());
                    if (capturedState == CAPTURED) {
                        payments.transition(p.id(), CAPTURED, REFUND_PENDING, pid, "late capture", Duration.ZERO);
                    }
                    metrics.compensation("refund_late_capture");
                }
            }
            case DECLINED -> {
                if (p.status().canTransitionTo(DECLINED)) {
                    fail(r, p, DECLINED, "payment declined (" + source + ")");
                }
            }
            case CANCELLED -> {
                if (p.status().canTransitionTo(VOIDED)) {
                    payments.transition(p.id(), p.status(), VOIDED, pid, null, null);
                    if (PAYMENT_IN_PROGRESS.contains(r.status())) {
                        releaseAndFail(r, "payment cancelled at provider");
                    }
                }
            }
            case REFUNDED -> {
                if (p.status().canTransitionTo(REFUNDED)) {
                    payments.transition(p.id(), p.status(), REFUNDED, pid, null, null);
                }
                if (r.status() == ReservationStatus.REFUND_PENDING) {
                    reservations.transitionLocked(rid, ReservationStatus.REFUND_PENDING, ReservationStatus.REFUNDED,
                            "refund confirmed (" + source + ")");
                    events.write(rid, BookingEvent.RESERVATION_REFUNDED);
                    metrics.reservationOutcome("refunded");
                }
            }
            default -> throw new IllegalStateException("Unhandled provider status " + snapshot.status());
        }
    }

    private void fail(ReservationRow r, PaymentRow p, PaymentStatus paymentTarget, String reason) {
        payments.transition(p.id(), p.status(), paymentTarget, null, reason, null);
        if (AWAITING_PAYMENT.contains(r.status())) {
            releaseAndFail(r, reason);
        }
    }

    /** Capture failed for an authorized payment: void the authorization, release the seats. */
    private void failAfterAuthorization(ReservationRow r, PaymentRow p, String reason) {
        payments.transition(p.id(), CAPTURE_PENDING, VOID_PENDING, null, reason, Duration.ZERO);
        if (r.status() == ReservationStatus.PAYMENT_AUTHORIZED) {
            releaseAndFail(r, reason);
        }
        metrics.compensation("void_after_capture_failure");
    }

    private void releaseAndFail(ReservationRow r, String reason) {
        seats.releaseHeld(r.id());
        reservations.transitionLocked(r.id(), r.status(), ReservationStatus.FAILED, reason);
        metrics.reservationOutcome("failed");
    }

    private void record(PaymentRow p, String operation, String key, ProviderResult result, long durationMs) {
        String outcome = switch (result) {
            case ProviderResult.Success s -> "SUCCESS";
            case ProviderResult.Declined d -> "DECLINED";
            case ProviderResult.Rejected rej -> "REJECTED";
            case ProviderResult.NotAttempted n -> "NOT_ATTEMPTED";
            case ProviderResult.Unknown u -> "UNKNOWN";
        };
        String code = switch (result) {
            case ProviderResult.Declined d -> d.code();
            case ProviderResult.Rejected rej -> rej.code();
            case ProviderResult.NotAttempted n -> n.reason();
            case ProviderResult.Unknown u -> u.reason();
            case ProviderResult.Success s -> null;
        };
        Integer http = result instanceof ProviderResult.Rejected rej ? rej.httpStatus() : null;
        payments.recordAttempt(p.id(), operation, key, outcome, http, code, durationMs);
    }
}
