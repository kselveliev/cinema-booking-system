package com.cinema.notification.scheduler;

import com.cinema.notification.client.MockEmailSender;
import com.cinema.notification.config.NotificationProperties;
import com.cinema.notification.model.Notification;
import com.cinema.notification.repository.NotificationRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sends pending notifications with retry and exponential backoff with jitter. After max attempts a notification
 * becomes FAILED (dead letter) and stays queryable and replayable. A failed notification never affects the
 * booking itself: the reservation is already COMPLETED in another service.
 */
@Component
public class NotificationSender {

    private static final Logger log = LoggerFactory.getLogger(NotificationSender.class);

    private final NotificationRepository notifications;
    private final MockEmailSender email;
    private final NotificationProperties props;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;

    public NotificationSender(NotificationRepository notifications, MockEmailSender email, NotificationProperties props,
                              TransactionTemplate tx, MeterRegistry meters) {
        this.notifications = notifications;
        this.email = email;
        this.props = props;
        this.tx = tx;
        this.meters = meters;
        Gauge.builder("notification.backlog", notifications, r -> r.countByStatus("PENDING")).register(meters);
        Gauge.builder("notification.dead", notifications, r -> r.countByStatus("FAILED")).register(meters);
    }

    @Scheduled(fixedDelayString = "${notification.poll-interval:1s}")
    public void sendDue() {
        List<Notification> batch = tx.execute(s -> notifications.claimDue(props.batchSize(), props.lease().toSeconds()));
        if (batch == null) {
            return;
        }
        for (Notification n : batch) {
            try {
                email.send(n.getRecipient(), n.getSubject(), n.getBody()); // no transaction open here
                tx.executeWithoutResult(s -> notifications.markSent(n.getId()));
                meters.counter("notification.sent").increment();
            } catch (RuntimeException e) {
                Duration retryIn = backoff(n.getAttempts());
                tx.executeWithoutResult(s -> notifications.markFailed(n.getId(), e.getMessage(),
                        retryIn.toMillis() / 1000.0, props.maxAttempts()));
                if (n.getAttempts() >= props.maxAttempts()) {
                    meters.counter("notification.dead_lettered").increment();
                    log.error("Notification {} for reservation {} dead-lettered after {} attempts",
                            n.getId(), n.getReservationId(), n.getAttempts());
                } else {
                    meters.counter("notification.retries").increment();
                    log.warn("Notification {} failed (attempt {}), retrying in {}", n.getId(), n.getAttempts(), retryIn);
                }
            }
        }
    }

    Duration backoff(int attempts) {
        long exp = props.baseBackoff().toMillis() * (1L << Math.min(attempts, 16));
        long capped = Math.min(exp, props.maxBackoff().toMillis());
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(capped / 2, capped + 1));
    }
}
