package com.cinema.reservation.repository;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class OutboxRepository {

    public record OutboxRow(UUID id, UUID aggregateId, String eventType, String payload, int attempts) {
    }

    public record OutboxSummary(UUID id, String eventType, String status, int attempts, String lastError) {
    }

    private final JdbcClient jdbc;

    public OutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Must be called inside the transaction that performs the state change the event describes. */
    public void insert(UUID id, UUID aggregateId, String eventType, String payloadJson) {
        jdbc.sql("""
                        INSERT INTO outbox_event (id, aggregate_id, event_type, payload)
                        VALUES (:id, :agg, :type, CAST(:payload AS jsonb))
                        """)
                .param("id", id).param("agg", aggregateId).param("type", eventType).param("payload", payloadJson)
                .update();
    }

    /**
     * Claims a batch with a <b>lease</b>. Rows are locked only for this short statement (SKIP LOCKED). The lease
     * ({@code claimed_by}, {@code lease_until}) is what protects the row while we make the HTTP call <i>after</i>
     * commit. If this instance crashes, the lease expires and another instance re-delivers (at-least-once).
     */
    public List<OutboxRow> claimBatch(String owner, int limit, Duration lease) {
        return jdbc.sql("""
                        UPDATE outbox_event o
                        SET claimed_by = :owner, lease_until = now() + make_interval(secs => :lease), attempts = o.attempts + 1
                        WHERE o.id IN (
                            SELECT id FROM outbox_event
                            WHERE status = 'PENDING' AND next_attempt_at <= now()
                              AND (lease_until IS NULL OR lease_until < now())
                            ORDER BY created_at
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED)
                        RETURNING o.id, o.aggregate_id, o.event_type, o.payload::text AS payload, o.attempts
                        """)
                .param("owner", owner).param("lease", lease.toMillis() / 1000.0).param("limit", limit)
                .query((rs, i) -> new OutboxRow(rs.getObject("id", UUID.class), rs.getObject("aggregate_id", UUID.class),
                        rs.getString("event_type"), rs.getString("payload"), rs.getInt("attempts")))
                .list();
    }

    /** Only the current lease holder may complete the row (guards against a stale worker after lease expiry). */
    public boolean markDelivered(UUID id, String owner) {
        return jdbc.sql("""
                        UPDATE outbox_event SET status = 'DELIVERED', delivered_at = now(), lease_until = NULL, last_error = NULL
                        WHERE id = :id AND claimed_by = :owner AND status = 'PENDING'
                        """)
                .param("id", id).param("owner", owner).update() == 1;
    }

    public boolean markFailed(UUID id, String owner, String error, Duration retryIn, int maxAttempts) {
        return jdbc.sql("""
                        UPDATE outbox_event
                        SET status = CASE WHEN attempts >= :max THEN 'DEAD' ELSE 'PENDING' END,
                            next_attempt_at = now() + make_interval(secs => :retry),
                            lease_until = NULL, claimed_by = NULL, last_error = :error
                        WHERE id = :id AND claimed_by = :owner AND status = 'PENDING'
                        """)
                .param("max", maxAttempts).param("retry", retryIn.toMillis() / 1000.0)
                .param("error", error.length() > 1000 ? error.substring(0, 1000) : error)
                .param("id", id).param("owner", owner).update() == 1;
    }

    /** Dead-letter replay: operator action after fixing the root cause. */
    public int replayDead() {
        return jdbc.sql("""
                        UPDATE outbox_event SET status = 'PENDING', attempts = 0, next_attempt_at = now(),
                               claimed_by = NULL, lease_until = NULL
                        WHERE status = 'DEAD'
                        """).update();
    }

    public List<OutboxSummary> list(String status, int limit) {
        return jdbc.sql("""
                        SELECT id, event_type, status, attempts, last_error FROM outbox_event
                        WHERE status = :s ORDER BY created_at DESC LIMIT :l
                        """)
                .param("s", status).param("l", limit)
                .query((rs, i) -> new OutboxSummary(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getInt(4), rs.getString(5)))
                .list();
    }

    public long countByStatus(String status) {
        return jdbc.sql("SELECT count(*) FROM outbox_event WHERE status = :s").param("s", status).query(Long.class).single();
    }

    public int deleteDeliveredOlderThan(Duration age, int limit) {
        return jdbc.sql("""
                        DELETE FROM outbox_event WHERE id IN (
                            SELECT id FROM outbox_event WHERE status = 'DELIVERED'
                              AND delivered_at < now() - make_interval(secs => :age) LIMIT :l)
                        """)
                .param("age", (double) age.toSeconds()).param("l", limit).update();
    }
}
