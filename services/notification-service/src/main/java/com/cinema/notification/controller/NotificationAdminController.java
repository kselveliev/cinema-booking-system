package com.cinema.notification.controller;

import com.cinema.notification.client.MockEmailSender;
import com.cinema.notification.model.Notification;
import com.cinema.notification.repository.NotificationRepository;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Operator endpoints under /internal (internal token required, never routed by the gateway). */
@RestController
@RequestMapping("/internal/admin/notifications")
@Validated
public class NotificationAdminController {

    public record NotificationView(UUID id, UUID reservationId, String eventType, String status, int attempts,
                                   String lastError) {
        static NotificationView of(Notification n) {
            return new NotificationView(n.getId(), n.getReservationId(), n.getEventType(), n.getStatus(), n.getAttempts(),
                    n.getLastError());
        }
    }

    private final NotificationRepository notifications;
    private final MockEmailSender email;

    public NotificationAdminController(NotificationRepository notifications, MockEmailSender email) {
        this.notifications = notifications;
        this.email = email;
    }

    @GetMapping
    public List<NotificationView> byStatus(@RequestParam(defaultValue = "FAILED") String status) {
        return notifications.findTop100ByStatusOrderByCreatedAtDesc(status).stream().map(NotificationView::of).toList();
    }

    @GetMapping("/reservation/{reservationId}")
    public List<NotificationView> forReservation(@PathVariable UUID reservationId) {
        return notifications.findByReservationId(reservationId).stream().map(NotificationView::of).toList();
    }

    @PostMapping("/replay-failed")
    @Transactional
    public Map<String, Integer> replayFailed() {
        return Map.of("replayed", notifications.replayFailed());
    }

    /** Demo hook: make the mock email provider fail a fraction of sends (0.0 to 1.0). */
    @PostMapping("/email-failure-rate")
    public Map<String, Double> setFailureRate(@RequestParam @DecimalMin("0.0") @DecimalMax("1.0") double rate) {
        email.setFailureRate(rate);
        return Map.of("emailFailureRate", email.failureRate());
    }
}
