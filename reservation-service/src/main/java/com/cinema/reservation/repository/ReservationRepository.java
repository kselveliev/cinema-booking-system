package com.cinema.reservation.repository;

import com.cinema.reservation.exception.InvalidStateTransitionException;
import com.cinema.reservation.model.ReservationRow;
import com.cinema.reservation.model.ReservationStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ReservationRepository {

    public record ReservationSeat(UUID seatId, String label, long priceMinor) {
    }

    public record Transition(String fromStatus, String toStatus, String reason, Instant at) {
    }

    private static final String COLUMNS = """
            id, user_id, screening_id, status, total_minor, currency, payment_token, held_until, failure_reason,
            created_at, updated_at, completed_at, now() AS db_now
            """;

    private final JdbcClient jdbc;

    public ReservationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts a PENDING reservation. The hold deadline is computed by the DB clock. */
    public Instant insertPending(UUID id, UUID userId, UUID screeningId, String currency, String paymentToken,
                                 Duration holdTtl) {
        Instant heldUntil = jdbc.sql("""
                        INSERT INTO reservation (id, user_id, screening_id, status, currency, payment_token, held_until,
                                                 next_action_at)
                        VALUES (:id, :user, :screening, 'PENDING', :currency, :token,
                                now() + make_interval(secs => :ttl), now())
                        RETURNING held_until
                        """)
                .param("id", id).param("user", userId).param("screening", screeningId)
                .param("currency", currency).param("token", paymentToken)
                .param("ttl", (double) holdTtl.toSeconds())
                .query((rs, i) -> rs.getTimestamp(1).toInstant())
                .single();
        logTransition(id, null, ReservationStatus.PENDING, "created");
        return heldUntil;
    }

    public Optional<ReservationRow> findById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM reservation WHERE id = :id")
                .param("id", id).query(ReservationRepository::map).optional();
    }

    /** Row lock for the duration of the (short) caller transaction. It serializes saga steps on one reservation. */
    public Optional<ReservationRow> lockById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM reservation WHERE id = :id FOR UPDATE")
                .param("id", id).query(ReservationRepository::map).optional();
    }

    public List<ReservationRow> findByUser(UUID userId, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM reservation WHERE user_id = :u ORDER BY created_at DESC LIMIT :l")
                .param("u", userId).param("l", limit).query(ReservationRepository::map).list();
    }

    /**
     * Conditional state transition: succeeds only if the row is still in {@code expected}. Validates the
     * transition against the state machine first, and records an audit row.
     *
     * @return false if another actor changed the state first (the caller must re-read and decide again)
     */
    public boolean transition(UUID id, ReservationStatus expected, ReservationStatus target, String reason) {
        if (!expected.canTransitionTo(target)) {
            throw new InvalidStateTransitionException("reservation", expected, target);
        }
        int updated = jdbc.sql("""
                        UPDATE reservation
                        SET status = :target, updated_at = now(), version = version + 1,
                            failure_reason = CASE WHEN :failure THEN :reason ELSE failure_reason END,
                            completed_at = CASE WHEN :target = 'COMPLETED' THEN now() ELSE completed_at END
                        WHERE id = :id AND status = :expected
                        """)
                .param("target", target.name())
                .param("failure", target == ReservationStatus.FAILED || target == ReservationStatus.EXPIRED)
                .param("reason", truncate(reason))
                .param("id", id)
                .param("expected", expected.name())
                .update();
        if (updated == 1) {
            logTransition(id, expected, target, reason);
            return true;
        }
        return false;
    }

    /** Like {@link #transition}, but the caller has locked the row, so a lost race is a bug. */
    public void transitionLocked(UUID id, ReservationStatus expected, ReservationStatus target, String reason) {
        if (!transition(id, expected, target, reason)) {
            throw new IllegalStateException("Reservation " + id + " was not in " + expected + " despite row lock");
        }
    }

    public void scheduleNextAction(UUID id, Duration delay) {
        jdbc.sql("UPDATE reservation SET next_action_at = now() + make_interval(secs => :d) WHERE id = :id")
                .param("d", delay.toMillis() / 1000.0).param("id", id).update();
    }

    public void setTotal(UUID id, long totalMinor) {
        jdbc.sql("UPDATE reservation SET total_minor = :t WHERE id = :id").param("t", totalMinor).param("id", id).update();
    }

    public void insertSeat(UUID reservationId, UUID screeningId, UUID seatId, String label, long priceMinor) {
        jdbc.sql("""
                        INSERT INTO reservation_seat (reservation_id, screening_id, seat_id, seat_label, price_minor)
                        VALUES (:r, :s, :seat, :label, :price)
                        """)
                .param("r", reservationId).param("s", screeningId).param("seat", seatId)
                .param("label", label).param("price", priceMinor)
                .update();
    }

    public List<ReservationSeat> seats(UUID reservationId) {
        return jdbc.sql("SELECT seat_id, seat_label, price_minor FROM reservation_seat WHERE reservation_id = :r ORDER BY seat_label")
                .param("r", reservationId)
                .query((rs, i) -> new ReservationSeat(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3)))
                .list();
    }

    /** Sets the confirmed flag. The partial unique index on (screening_id, seat_id) WHERE confirmed is a second guard. */
    public int markSeatsConfirmed(UUID reservationId, boolean confirmed) {
        return jdbc.sql("UPDATE reservation_seat SET confirmed = :c WHERE reservation_id = :r")
                .param("c", confirmed).param("r", reservationId).update();
    }

    public List<Transition> transitions(UUID reservationId) {
        return jdbc.sql("""
                        SELECT from_status, to_status, reason, created_at FROM reservation_transition
                        WHERE reservation_id = :r ORDER BY id
                        """)
                .param("r", reservationId)
                .query((rs, i) -> new Transition(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getTimestamp(4).toInstant()))
                .list();
    }

    /** Claims expired holds. SKIP LOCKED lets several instances run the expiry job without blocking each other. */
    public List<ReservationRow> lockExpiredHolds(int limit) {
        return jdbc.sql("SELECT " + COLUMNS + """
                         FROM reservation
                        WHERE status IN ('SEATS_HELD', 'PAYMENT_PENDING', 'PAYMENT_UNKNOWN', 'PAYMENT_AUTHORIZED')
                          AND held_until < now()
                        ORDER BY held_until
                        LIMIT :limit
                        FOR UPDATE SKIP LOCKED
                        """)
                .param("limit", limit).query(ReservationRepository::map).list();
    }

    /**
     * Claims reservations whose next saga step is due and pushes next_action_at forward (a lease), so another
     * instance does not pick the same reservation while this one works on it.
     */
    public List<UUID> claimDueForRecovery(int limit, Duration lease) {
        return jdbc.sql("""
                        UPDATE reservation SET next_action_at = now() + make_interval(secs => :lease)
                        WHERE id IN (
                            SELECT id FROM reservation
                            WHERE status IN ('SEATS_HELD', 'PAYMENT_AUTHORIZED', 'PAYMENT_CAPTURED')
                              AND next_action_at <= now()
                            ORDER BY next_action_at
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED)
                        RETURNING id
                        """)
                .param("lease", (double) lease.toSeconds()).param("limit", limit)
                .query(UUID.class).list();
    }

    public long countByStatus(ReservationStatus status) {
        return jdbc.sql("SELECT count(*) FROM reservation WHERE status = :s").param("s", status.name())
                .query(Long.class).single();
    }

    private void logTransition(UUID id, ReservationStatus from, ReservationStatus to, String reason) {
        jdbc.sql("""
                        INSERT INTO reservation_transition (reservation_id, from_status, to_status, reason)
                        VALUES (:id, :from, :to, :reason)
                        """)
                .param("id", id).param("from", from == null ? null : from.name()).param("to", to.name())
                .param("reason", truncate(reason))
                .update();
    }

    private static String truncate(String reason) {
        if (reason == null) {
            return null;
        }
        return reason.length() <= 255 ? reason : reason.substring(0, 255);
    }

    static ReservationRow map(ResultSet rs, int rowNum) throws SQLException {
        return new ReservationRow(
                rs.getObject("id", UUID.class),
                rs.getObject("user_id", UUID.class),
                rs.getObject("screening_id", UUID.class),
                ReservationStatus.valueOf(rs.getString("status")),
                rs.getLong("total_minor"),
                rs.getString("currency"),
                rs.getString("payment_token"),
                instant(rs.getTimestamp("held_until")),
                rs.getString("failure_reason"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")),
                instant(rs.getTimestamp("completed_at")),
                instant(rs.getTimestamp("db_now")));
    }

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
