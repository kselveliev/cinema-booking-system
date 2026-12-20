package com.cinema.reservation.repository;

import com.cinema.reservation.exception.InvalidStateTransitionException;
import com.cinema.reservation.model.PaymentRow;
import com.cinema.reservation.model.PaymentStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentRepository {

    /** Statuses the reconciler works on. Entering one resets the attempt counter (fresh backoff). */
    static final Set<PaymentStatus> RECONCILABLE =
            EnumSet.of(PaymentStatus.UNKNOWN, PaymentStatus.VOID_PENDING, PaymentStatus.REFUND_PENDING);

    private static final String COLUMNS =
            "id, reservation_id, status, provider_payment_id, amount_minor, currency, reconcile_attempts, last_error";

    private final JdbcClient jdbc;

    public PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insertNew(UUID id, UUID reservationId, long amountMinor, String currency) {
        jdbc.sql("""
                        INSERT INTO payment (id, reservation_id, status, amount_minor, currency)
                        VALUES (:id, :r, 'NEW', :amount, :currency)
                        """)
                .param("id", id).param("r", reservationId).param("amount", amountMinor).param("currency", currency)
                .update();
    }

    public Optional<PaymentRow> findByReservation(UUID reservationId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM payment WHERE reservation_id = :r")
                .param("r", reservationId).query(PaymentRepository::map).optional();
    }

    public Optional<PaymentRow> lockByReservation(UUID reservationId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM payment WHERE reservation_id = :r FOR UPDATE")
                .param("r", reservationId).query(PaymentRepository::map).optional();
    }

    /**
     * Conditional transition, validated by the payment state machine.
     *
     * @param reconcileIn when set, schedules the payment for the reconciler after this delay; null clears it
     */
    public boolean transition(UUID paymentId, PaymentStatus expected, PaymentStatus target, String providerPaymentId,
                              String lastError, Duration reconcileIn) {
        if (!expected.canTransitionTo(target)) {
            throw new InvalidStateTransitionException("payment", expected, target);
        }
        return jdbc.sql("""
                        UPDATE payment
                        SET status = :target,
                            provider_payment_id = COALESCE(:providerId, provider_payment_id),
                            last_error = :lastError,
                            next_reconcile_at = CASE WHEN :scheduled THEN now() + make_interval(secs => :delay) ELSE NULL END,
                            reconcile_attempts = CASE WHEN :resetAttempts THEN 0 ELSE reconcile_attempts END,
                            updated_at = now(), version = version + 1
                        WHERE id = :id AND status = :expected
                        """)
                .param("target", target.name())
                .param("providerId", providerPaymentId)
                .param("lastError", lastError == null ? null : truncate(lastError, 512))
                .param("scheduled", reconcileIn != null)
                .param("delay", reconcileIn == null ? 0.0 : reconcileIn.toMillis() / 1000.0)
                .param("resetAttempts", RECONCILABLE.contains(target) && !RECONCILABLE.contains(expected))
                .param("id", paymentId)
                .param("expected", expected.name())
                .update() == 1;
    }

    /**
     * Claims payments that need reconciliation or compensation. It leases them by pushing next_reconcile_at forward
     * with exponential backoff (capped), so a failing payment is retried less often and another instance won't
     * grab it concurrently.
     */
    public List<PaymentRow> claimForReconciliation(int limit, Duration baseBackoff, Duration maxBackoff) {
        return jdbc.sql("""
                        UPDATE payment p
                        SET reconcile_attempts = p.reconcile_attempts + 1,
                            next_reconcile_at = now() + make_interval(secs =>
                                LEAST(:max, :base * power(2, LEAST(p.reconcile_attempts, 16)))
                                * (0.75 + random() * 0.5))
                        WHERE p.id IN (
                            SELECT id FROM payment
                            WHERE status IN ('UNKNOWN', 'VOID_PENDING', 'REFUND_PENDING')
                              AND next_reconcile_at <= now()
                            ORDER BY next_reconcile_at
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED)
                        RETURNING p.id, p.reservation_id, p.status, p.provider_payment_id, p.amount_minor, p.currency,
                                  p.reconcile_attempts, p.last_error
                        """)
                .param("max", (double) maxBackoff.toSeconds())
                .param("base", baseBackoff.toMillis() / 1000.0)
                .param("limit", limit)
                .query(PaymentRepository::map)
                .list();
    }

    public void recordAttempt(UUID paymentId, String operation, String idempotencyKey, String outcome, Integer httpStatus,
                              String errorCode, long durationMs) {
        jdbc.sql("""
                        INSERT INTO payment_attempt (id, payment_id, operation, idempotency_key, outcome, http_status,
                                                     error_code, duration_ms)
                        VALUES (:id, :p, :op, :key, :outcome, :http, :code, :ms)
                        """)
                .param("id", UUID.randomUUID()).param("p", paymentId).param("op", operation).param("key", idempotencyKey)
                .param("outcome", outcome).param("http", httpStatus)
                .param("code", errorCode == null ? null : truncate(errorCode, 64))
                .param("ms", (int) Math.min(durationMs, Integer.MAX_VALUE))
                .update();
    }

    /**
     * Reservations whose provider call has been "in flight" longer than any call can take: the instance making
     * the call most likely crashed. Plain read (no lock). The caller locks reservation, then payment, in the
     * standard order and re-checks.
     */
    public List<UUID> findStaleInFlight(Duration staleAfter, int limit) {
        return jdbc.sql("""
                        SELECT reservation_id FROM payment
                        WHERE status IN ('AUTH_PENDING', 'CAPTURE_PENDING')
                          AND updated_at < now() - make_interval(secs => :stale)
                        ORDER BY updated_at LIMIT :limit
                        """)
                .param("stale", (double) staleAfter.toSeconds()).param("limit", limit)
                .query(UUID.class).list();
    }

    public boolean isStaleInFlight(UUID paymentId, Duration staleAfter) {
        return jdbc.sql("""
                        SELECT count(*) FROM payment WHERE id = :id AND status IN ('AUTH_PENDING', 'CAPTURE_PENDING')
                          AND updated_at < now() - make_interval(secs => :stale)
                        """)
                .param("id", paymentId).param("stale", (double) staleAfter.toSeconds())
                .query(Long.class).single() > 0;
    }

    public long countReconciliationBacklog() {
        return jdbc.sql("SELECT count(*) FROM payment WHERE status IN ('UNKNOWN', 'VOID_PENDING', 'REFUND_PENDING')")
                .query(Long.class).single();
    }

    public long countStuck(int minAttempts) {
        return jdbc.sql("""
                        SELECT count(*) FROM payment
                        WHERE status IN ('UNKNOWN', 'VOID_PENDING', 'REFUND_PENDING') AND reconcile_attempts >= :n
                        """)
                .param("n", minAttempts).query(Long.class).single();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    static PaymentRow map(ResultSet rs, int rowNum) throws SQLException {
        return new PaymentRow(rs.getObject("id", UUID.class), rs.getObject("reservation_id", UUID.class),
                PaymentStatus.valueOf(rs.getString("status")), rs.getString("provider_payment_id"),
                rs.getLong("amount_minor"), rs.getString("currency"), rs.getInt("reconcile_attempts"),
                rs.getString("last_error"));
    }
}
