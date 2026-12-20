package com.cinema.reservation.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Authoritative seat inventory. Every mutation is an <b>atomic conditional update</b> whose affected-row count
 * tells us whether we won:
 *
 * <pre>
 * UPDATE screening_seat SET status='HELD', reservation_id=:r, held_until=:t
 * WHERE screening_id=:s AND seat_id=:seat AND status='FREE'
 * </pre>
 *
 * Under READ COMMITTED, a concurrent transaction that blocks on the same row re-evaluates the WHERE clause
 * against the newly committed row version after the first commits. It therefore sees status='HELD' and updates
 * 0 rows. Exactly one caller can win a seat, with no explicit locks, no version columns and no retries.
 */
@Repository
public class SeatInventoryRepository {

    public record SeatRow(UUID seatId, String label, long priceMinor, String currency, String status) {
    }

    private final JdbcClient jdbc;

    public SeatInventoryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @return 1 if this reservation now holds the seat (subject to commit), 0 if the seat was not FREE. */
    public int holdSeat(UUID screeningId, UUID seatId, UUID reservationId, Instant heldUntil) {
        return jdbc.sql("""
                        UPDATE screening_seat
                        SET status = 'HELD', reservation_id = :reservationId, held_until = :heldUntil,
                            version = version + 1, updated_at = now()
                        WHERE screening_id = :screeningId AND seat_id = :seatId AND status = 'FREE'
                        """)
                .param("reservationId", reservationId)
                .param("heldUntil", Timestamp.from(heldUntil))
                .param("screeningId", screeningId)
                .param("seatId", seatId)
                .update();
    }

    public record SeatValidation(int existing, String currency, boolean singleCurrency) {
    }

    /** Validates that the requested seats exist in the screening (read only, no locks). */
    public SeatValidation validate(UUID screeningId, Collection<UUID> seatIds) {
        return jdbc.sql("""
                        SELECT count(*) AS n, min(currency) AS cmin, max(currency) AS cmax
                        FROM screening_seat WHERE screening_id = :s AND seat_id IN (:ids)
                        """)
                .param("s", screeningId)
                .param("ids", seatIds)
                .query((rs, i) -> new SeatValidation(rs.getInt("n"), rs.getString("cmin"),
                        rs.getString("cmin") != null && rs.getString("cmin").equals(rs.getString("cmax"))))
                .single();
    }

    /** Releases only seats still HELD by this reservation (ownership check in the WHERE clause). */
    public int releaseHeld(UUID reservationId) {
        return jdbc.sql("""
                        UPDATE screening_seat
                        SET status = 'FREE', reservation_id = NULL, held_until = NULL, version = version + 1, updated_at = now()
                        WHERE reservation_id = :r AND status = 'HELD'
                        """)
                .param("r", reservationId)
                .update();
    }

    /** Releases BOOKED seats of a cancelled booking (again conditional on ownership). */
    public int releaseBooked(UUID reservationId) {
        return jdbc.sql("""
                        UPDATE screening_seat
                        SET status = 'FREE', reservation_id = NULL, held_until = NULL, version = version + 1, updated_at = now()
                        WHERE reservation_id = :r AND status = 'BOOKED'
                        """)
                .param("r", reservationId)
                .update();
    }

    /** Conditional confirmation: HELD -> BOOKED only for seats this reservation still owns. */
    public int confirm(UUID reservationId) {
        return jdbc.sql("""
                        UPDATE screening_seat
                        SET status = 'BOOKED', held_until = NULL, version = version + 1, updated_at = now()
                        WHERE reservation_id = :r AND status = 'HELD'
                        """)
                .param("r", reservationId)
                .update();
    }

    public List<SeatRow> seatsOwnedBy(UUID reservationId) {
        return jdbc.sql("""
                        SELECT seat_id, seat_label, price_minor, currency, status FROM screening_seat
                        WHERE reservation_id = :r ORDER BY seat_label
                        """)
                .param("r", reservationId)
                .query((rs, i) -> new SeatRow(rs.getObject("seat_id", UUID.class), rs.getString("seat_label"),
                        rs.getLong("price_minor"), rs.getString("currency"), rs.getString("status")))
                .list();
    }

    public List<SeatRow> availability(UUID screeningId) {
        return jdbc.sql("""
                        SELECT seat_id, seat_label, price_minor, currency, status FROM screening_seat
                        WHERE screening_id = :s
                        ORDER BY substring(seat_label, 1, 1), length(seat_label), seat_label
                        """)
                .param("s", screeningId)
                .query((rs, i) -> new SeatRow(rs.getObject("seat_id", UUID.class), rs.getString("seat_label"),
                        rs.getLong("price_minor"), rs.getString("currency"), rs.getString("status")))
                .list();
    }

    public long countByStatus(String status) {
        return jdbc.sql("SELECT count(*) FROM screening_seat WHERE status = :st").param("st", status)
                .query(Long.class).single();
    }
}
