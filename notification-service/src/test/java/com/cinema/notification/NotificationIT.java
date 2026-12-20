package com.cinema.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.cinema.common.events.BookingEvent;
import com.cinema.notification.delivery.MockEmailSender;
import com.cinema.notification.delivery.NotificationSender;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "notification.scheduling.enabled=false",
        "cinema.internal-api.token=test-internal-token-123",
        "notification.max-attempts=2",
        "notification.base-backoff=1ms",
        "notification.max-backoff=2ms"})
class NotificationIT {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    TestRestTemplate http;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    NotificationSender sender;
    @Autowired
    MockEmailSender email;

    @BeforeEach
    void clean() {
        email.setFailureRate(0);
        jdbc.execute("DELETE FROM notification; DELETE FROM processed_event;");
    }

    static BookingEvent event(UUID eventId) {
        return new BookingEvent(eventId, BookingEvent.RESERVATION_COMPLETED, UUID.randomUUID(), UUID.randomUUID(),
                "user1@example.com", UUID.randomUUID(), "The Last Horizon", Instant.now(), List.of("A1", "A2"), 2400, "EUR",
                Instant.now());
    }

    ResponseEntity<JsonNode> deliver(BookingEvent e, String token) {
        HttpHeaders h = new HttpHeaders();
        h.set("X-Internal-Token", token);
        return http.exchange("/internal/events", HttpMethod.POST, new HttpEntity<>(e, h), JsonNode.class);
    }

    @Test
    void duplicateDeliveryOfTheSameEventCreatesOneNotification() {
        BookingEvent e = event(UUID.randomUUID());

        assertThat(deliver(e, "test-internal-token-123").getStatusCode().value()).isEqualTo(202);
        ResponseEntity<JsonNode> again = deliver(e, "test-internal-token-123");

        assertThat(again.getStatusCode().value()).isEqualTo(200);
        assertThat(again.getBody().get("status").asText()).isEqualTo("duplicate");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification", Integer.class)).isEqualTo(1);
    }

    @Test
    void internalEndpointRequiresToken() {
        assertThat(deliver(event(UUID.randomUUID()), "wrong").getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void sendSucceedsAndMarksSent() {
        deliver(event(UUID.randomUUID()), "test-internal-token-123");
        sender.sendDue();
        assertThat(jdbc.queryForObject("SELECT status FROM notification", String.class)).isEqualTo("SENT");
    }

    @Test
    void failingEmailIsRetriedThenDeadLetteredThenReplayed() throws Exception {
        deliver(event(UUID.randomUUID()), "test-internal-token-123");
        email.setFailureRate(1.0);

        sender.sendDue();
        assertThat(jdbc.queryForObject("SELECT status FROM notification", String.class)).isEqualTo("PENDING");
        // Backoff is 1-2 ms here, but "due" is judged by the database clock (inside the Docker VM), so poll with a
        // deadline instead of relying on one fixed sleep. A one-shot 20 ms sleep was flaky on a loaded machine.
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while ("PENDING".equals(jdbc.queryForObject("SELECT status FROM notification", String.class))
                && System.nanoTime() < deadline) {
            Thread.sleep(20);
            sender.sendDue();
        }
        assertThat(jdbc.queryForObject("SELECT status FROM notification", String.class)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT attempts FROM notification", Integer.class)).isEqualTo(2);

        email.setFailureRate(0);
        HttpHeaders h = new HttpHeaders();
        h.set("X-Internal-Token", "test-internal-token-123");
        http.exchange("/internal/admin/notifications/replay-failed", HttpMethod.POST, new HttpEntity<>(h), JsonNode.class);
        sender.sendDue();
        assertThat(jdbc.queryForObject("SELECT status FROM notification", String.class)).isEqualTo("SENT");
    }
}
