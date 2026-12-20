package com.cinema.reservation.scheduler;

import com.cinema.reservation.repository.OutboxRepository;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Transactional outbox relay: claim (short tx), then deliver over HTTP (no tx, no locks held), then mark
 * the result (short tx). Delivery is at least once. A crash between "delivered" and "marked" re-delivers after
 * the lease expires, and the consumer deduplicates on {@code eventId}.
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final OutboxRepository outbox;
    private final RestClient notificationRestClient;
    private final TransactionTemplate tx;
    private final String instanceId;
    private final int batchSize;
    private final Duration lease;
    private final int maxAttempts;
    private final Duration baseBackoff;
    private final Duration maxBackoff;

    public OutboxPublisher(OutboxRepository outbox, RestClient notificationRestClient, TransactionTemplate tx,
                           @Value("${outbox.batch-size}") int batchSize,
                           @Value("${outbox.lease}") Duration lease,
                           @Value("${outbox.max-attempts}") int maxAttempts,
                           @Value("${outbox.base-backoff}") Duration baseBackoff,
                           @Value("${outbox.max-backoff}") Duration maxBackoff) {
        this.outbox = outbox;
        this.notificationRestClient = notificationRestClient;
        this.tx = tx;
        this.batchSize = batchSize;
        this.lease = lease;
        this.maxAttempts = maxAttempts;
        this.baseBackoff = baseBackoff;
        this.maxBackoff = maxBackoff;
        this.instanceId = hostName() + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Scheduled(fixedDelayString = "${outbox.poll-interval}")
    public void publishPending() {
        List<OutboxRepository.OutboxRow> batch = tx.execute(s -> outbox.claimBatch(instanceId, batchSize, lease));
        if (batch == null || batch.isEmpty()) {
            return;
        }
        for (OutboxRepository.OutboxRow row : batch) {
            deliver(row);
        }
    }

    void deliver(OutboxRepository.OutboxRow row) {
        try {
            notificationRestClient.post().uri("/internal/events")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(row.payload())
                    .retrieve()
                    .toBodilessEntity();
            tx.executeWithoutResult(s -> outbox.markDelivered(row.id(), instanceId));
        } catch (RestClientException e) {
            Duration retryIn = backoff(row.attempts());
            tx.executeWithoutResult(s -> outbox.markFailed(row.id(), instanceId, e.getMessage() == null
                    ? e.getClass().getSimpleName() : e.getMessage(), retryIn, maxAttempts));
            if (row.attempts() >= maxAttempts) {
                log.error("Outbox event {} ({}) moved to DEAD after {} attempts", row.id(), row.eventType(), row.attempts());
            } else {
                log.warn("Outbox delivery of {} failed (attempt {}), retry in {}", row.id(), row.attempts(), retryIn);
            }
        }
    }

    /** Exponential backoff with full jitter, capped. */
    Duration backoff(int attempts) {
        long exp = baseBackoff.toMillis() * (1L << Math.min(attempts, 16));
        long capped = Math.min(exp, maxBackoff.toMillis());
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(capped / 2, capped + 1));
    }

    @Scheduled(fixedDelayString = "${outbox.cleanup-interval:1h}")
    public void cleanup() {
        tx.executeWithoutResult(s -> outbox.deleteDeliveredOlderThan(Duration.ofDays(7), 1000));
    }

    private static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown";
        }
    }
}
