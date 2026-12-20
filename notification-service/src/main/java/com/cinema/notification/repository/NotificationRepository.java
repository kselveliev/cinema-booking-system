package com.cinema.notification.repository;

import com.cinema.notification.model.Notification;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface NotificationRepository extends JpaRepository<Notification, UUID> {

    @Modifying
    @Query(value = "INSERT INTO processed_event (event_id, event_type) VALUES (:id, :type) ON CONFLICT (event_id) DO NOTHING",
            nativeQuery = true)
    int markProcessed(@Param("id") UUID eventId, @Param("type") String eventType);

    /** Lease-based claim: rows are locked only for this statement; next_attempt_at pushed forward protects the send. */
    @Query(value = """
            UPDATE notification n SET attempts = n.attempts + 1, updated_at = now(),
                   next_attempt_at = now() + make_interval(secs => :leaseSeconds)
            WHERE n.id IN (SELECT id FROM notification WHERE status = 'PENDING' AND next_attempt_at <= now()
                           ORDER BY next_attempt_at LIMIT :limit FOR UPDATE SKIP LOCKED)
            RETURNING n.*
            """, nativeQuery = true)
    List<Notification> claimDue(@Param("limit") int limit, @Param("leaseSeconds") double leaseSeconds);

    @Modifying
    @Query(value = "UPDATE notification SET status = 'SENT', sent_at = now(), updated_at = now(), last_error = NULL WHERE id = :id",
            nativeQuery = true)
    int markSent(@Param("id") UUID id);

    @Modifying
    @Query(value = """
            UPDATE notification
            SET status = CASE WHEN attempts >= :maxAttempts THEN 'FAILED' ELSE 'PENDING' END,
                next_attempt_at = now() + make_interval(secs => :retrySeconds),
                last_error = :error, updated_at = now()
            WHERE id = :id
            """, nativeQuery = true)
    int markFailed(@Param("id") UUID id, @Param("error") String error, @Param("retrySeconds") double retrySeconds,
                   @Param("maxAttempts") int maxAttempts);

    @Modifying
    @Query(value = """
            UPDATE notification SET status = 'PENDING', attempts = 0, next_attempt_at = now(), updated_at = now()
            WHERE status = 'FAILED'
            """, nativeQuery = true)
    int replayFailed();

    long countByStatus(String status);

    List<Notification> findTop100ByStatusOrderByCreatedAtDesc(String status);

    List<Notification> findByReservationId(UUID reservationId);
}
