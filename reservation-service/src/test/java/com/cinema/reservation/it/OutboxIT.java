package com.cinema.reservation.it;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.cinema.reservation.repository.OutboxRepository;
import com.cinema.reservation.scheduler.OutboxPublisher;
import com.cinema.reservation.support.AbstractReservationIT;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** At-least-once delivery: retries, dead letters, replay, and redelivery after a crashed relay's lease expires. */
class OutboxIT extends AbstractReservationIT {

    @Autowired
    OutboxPublisher publisher;
    @Autowired
    OutboxRepository outbox;

    UUID reservationId;

    @BeforeEach
    void completedBooking() {
        provider.happyPath();
        UUID screening = futureScreening();
        reservationId = UUID.fromString(reserve(user(80), key(), screening, seats(screening, 1)).getBody().get("id").asText());
        awaitStatus(reservationId, "COMPLETED");
        awaitSagaIdle();
    }

    private String outboxStatus() {
        return jdbc.queryForObject("SELECT status FROM outbox_event WHERE aggregate_id = ?", String.class, reservationId);
    }

    @Test
    void notificationOutageDeadLettersTheEventAndReplayDeliversIt() throws Exception {
        NOTIFICATIONS.stubFor(post(urlPathEqualTo("/internal/events")).willReturn(aResponse().withStatus(503)));

        publisher.publishPending();
        assertThat(outboxStatus()).isEqualTo("PENDING");
        Thread.sleep(50); // backoff is 10-20 ms in tests
        publisher.publishPending();
        assertThat(outboxStatus()).as("max-attempts=2 in tests").isEqualTo("DEAD");
        assertThat(status(reservationId)).as("a notification failure never affects the booking").isEqualTo("COMPLETED");

        NOTIFICATIONS.resetAll();
        NOTIFICATIONS.stubFor(post(urlPathEqualTo("/internal/events")).willReturn(aResponse().withStatus(202)));
        assertThat(outbox.replayDead()).isEqualTo(1);
        publisher.publishPending();

        assertThat(outboxStatus()).isEqualTo("DELIVERED");
        NOTIFICATIONS.verify(1, postRequestedFor(urlPathEqualTo("/internal/events")));
    }

    @Test
    void eventClaimedByACrashedRelayIsRedeliveredAfterItsLeaseExpires() {
        NOTIFICATIONS.stubFor(post(urlPathEqualTo("/internal/events")).willReturn(aResponse().withStatus(202)));
        // A relay instance claims the event, then dies before sending or marking it
        assertThat(outbox.claimBatch("crashed-instance", 10, Duration.ofMillis(200))).hasSize(1);

        publisher.publishPending();
        assertThat(outboxStatus()).as("leased to another owner: not touched").isEqualTo("PENDING");
        NOTIFICATIONS.verify(0, postRequestedFor(urlPathEqualTo("/internal/events")));

        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(3)).pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    publisher.publishPending();
                    assertThat(outboxStatus()).isEqualTo("DELIVERED");
                });
        // The crashed owner's late acknowledgement must not corrupt the row
        assertThat(outbox.markFailed(jdbc.queryForObject("SELECT id FROM outbox_event WHERE aggregate_id = ?", UUID.class,
                reservationId), "crashed-instance", "late", Duration.ZERO, 10)).isFalse();
        assertThat(outboxStatus()).isEqualTo("DELIVERED");
    }
}
