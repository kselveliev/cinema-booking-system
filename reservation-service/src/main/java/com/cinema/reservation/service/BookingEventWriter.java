package com.cinema.reservation.service;

import com.cinema.common.events.BookingEvent;
import com.cinema.reservation.repository.OutboxRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes a {@link BookingEvent} to the outbox. Propagation MANDATORY enforces the pattern: this must run inside
 * the same transaction as the state change, or it fails loudly.
 */
@Component
public class BookingEventWriter {

    private final JdbcClient jdbc;
    private final OutboxRepository outbox;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public BookingEventWriter(JdbcClient jdbc, OutboxRepository outbox, ObjectMapper objectMapper, Clock clock) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void write(UUID reservationId, String eventType) {
        BookingEvent event = jdbc.sql("""
                        SELECT r.user_id, u.email, r.screening_id, s.movie_title, s.starts_at, r.total_minor, r.currency
                        FROM reservation r JOIN app_user u ON u.id = r.user_id JOIN screening s ON s.id = r.screening_id
                        WHERE r.id = :r
                        """)
                .param("r", reservationId)
                .query((rs, i) -> new BookingEvent(UUID.randomUUID(), eventType, reservationId,
                        rs.getObject("user_id", UUID.class), rs.getString("email"), rs.getObject("screening_id", UUID.class),
                        rs.getString("movie_title"), rs.getTimestamp("starts_at").toInstant(), seatLabels(reservationId),
                        rs.getLong("total_minor"), rs.getString("currency"), clock.instant()))
                .single();
        try {
            outbox.insert(event.eventId(), reservationId, eventType, objectMapper.writeValueAsString(event));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize booking event", e);
        }
    }

    private List<String> seatLabels(UUID reservationId) {
        return jdbc.sql("SELECT seat_label FROM reservation_seat WHERE reservation_id = :r ORDER BY seat_label")
                .param("r", reservationId).query(String.class).list();
    }
}
