package com.cinema.reservation.repository;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Client-facing idempotency (Idempotency-Key header). The record is inserted <b>first</b> in the reservation
 * transaction. A concurrent duplicate blocks on the primary key until the first transaction finishes:
 * <ul>
 *   <li>first commits: the duplicate's insert does nothing, and it replays the stored reservation;</li>
 *   <li>first rolls back (e.g. seat taken): the duplicate proceeds as a fresh request.</li>
 * </ul>
 */
@Repository
public class IdempotencyRepository {

    public record Record(String requestHash, UUID reservationId) {
    }

    private final JdbcClient jdbc;

    public IdempotencyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true if inserted (first time this key is seen) */
    public boolean insertIfAbsent(UUID userId, String key, String requestHash, UUID reservationId, Duration retention) {
        return jdbc.sql("""
                        INSERT INTO idempotency_record (user_id, idempotency_key, request_hash, reservation_id, expires_at)
                        VALUES (:u, :k, :h, :r, now() + make_interval(secs => :ret))
                        ON CONFLICT (user_id, idempotency_key) DO NOTHING
                        """)
                .param("u", userId).param("k", key).param("h", requestHash).param("r", reservationId)
                .param("ret", (double) retention.toSeconds())
                .update() == 1;
    }

    public Optional<Record> find(UUID userId, String key) {
        return jdbc.sql("SELECT request_hash, reservation_id FROM idempotency_record WHERE user_id = :u AND idempotency_key = :k")
                .param("u", userId).param("k", key)
                .query((rs, i) -> new Record(rs.getString(1), rs.getObject(2, UUID.class)))
                .optional();
    }

    public int deleteExpired(int limit) {
        return jdbc.sql("""
                        DELETE FROM idempotency_record WHERE ctid IN (
                            SELECT ctid FROM idempotency_record WHERE expires_at < now() LIMIT :l)
                        """)
                .param("l", limit).update();
    }
}
