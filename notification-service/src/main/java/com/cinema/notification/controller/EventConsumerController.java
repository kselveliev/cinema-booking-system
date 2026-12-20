package com.cinema.notification.controller;

import com.cinema.common.events.BookingEvent;
import com.cinema.notification.model.Notification;
import com.cinema.notification.repository.NotificationRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.text.NumberFormat;
import java.time.Clock;
import java.util.Currency;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Idempotent event consumer (outbox relay target, internal token required). Recording the event id and creating
 * the notification happen in one transaction, so a redelivered event is acknowledged without a second email.
 * The actual send happens asynchronously. A slow or failing mail provider never makes the publisher wait or
 * fail, and it never affects the booking.
 */
@RestController
public class EventConsumerController {

    private static final Logger log = LoggerFactory.getLogger(EventConsumerController.class);

    private final NotificationRepository notifications;
    private final Clock clock;
    private final MeterRegistry meters;

    public EventConsumerController(NotificationRepository notifications, Clock clock, MeterRegistry meters) {
        this.notifications = notifications;
        this.clock = clock;
        this.meters = meters;
    }

    @PostMapping("/internal/events")
    @Transactional
    public ResponseEntity<Map<String, String>> consume(@RequestBody BookingEvent event) {
        if (event.eventId() == null || event.reservationId() == null || event.customerEmail() == null) {
            return ResponseEntity.badRequest().body(Map.of("status", "invalid"));
        }
        if (notifications.markProcessed(event.eventId(), event.eventType()) == 0) {
            meters.counter("notification.events", "result", "duplicate").increment();
            log.info("Duplicate event {} acknowledged without side effects", event.eventId());
            return ResponseEntity.ok(Map.of("status", "duplicate"));
        }
        notifications.save(new Notification(event.eventId(), event.reservationId(), event.eventType(),
                event.customerEmail(), subject(event), body(event), clock.instant()));
        meters.counter("notification.events", "result", "accepted").increment();
        return ResponseEntity.accepted().body(Map.of("status", "accepted"));
    }

    static String subject(BookingEvent e) {
        return switch (e.eventType()) {
            case BookingEvent.RESERVATION_COMPLETED -> "Your tickets for " + e.movieTitle();
            case BookingEvent.RESERVATION_CANCELLED -> "Your booking for " + e.movieTitle() + " was cancelled";
            case BookingEvent.RESERVATION_REFUNDED -> "Refund issued for " + e.movieTitle();
            default -> "Booking update";
        };
    }

    static String body(BookingEvent e) {
        NumberFormat money = NumberFormat.getCurrencyInstance(Locale.UK);
        money.setCurrency(Currency.getInstance(e.currency()));
        return "Reservation " + e.reservationId() + "\nMovie: " + e.movieTitle() + "\nStarts: " + e.screeningStartsAt()
                + "\nSeats: " + String.join(", ", e.seatLabels()) + "\nAmount: " + money.format(e.amountMinor() / 100.0);
    }
}
