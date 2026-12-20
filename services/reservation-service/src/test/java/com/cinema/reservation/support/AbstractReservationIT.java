package com.cinema.reservation.support;

import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Shared harness: one real PostgreSQL (Testcontainers) for the whole suite, WireMock standing in for the
 * payment provider and the notification service, and scheduled jobs disabled, so tests drive them
 * explicitly and deterministically.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "booking.scheduling.enabled=false",
        "payment.provider.read-timeout=500ms",
        "payment.provider.operation-deadline=3s",
        "payment.provider.api-key=test-provider-key",
        "payment.provider.webhook-secret=test-webhook-secret",
        "cinema.internal-api.token=test-internal-token-123",
        // One scenario's own retries (3 failures) must not open the breaker; the breaker test produces 6 in a row.
        "resilience4j.circuitbreaker.instances.paymentProvider.sliding-window-type=COUNT_BASED",
        "resilience4j.circuitbreaker.instances.paymentProvider.sliding-window-size=6",
        "resilience4j.circuitbreaker.instances.paymentProvider.minimum-number-of-calls=6",
        "resilience4j.circuitbreaker.instances.paymentProvider.failure-rate-threshold=80",
        "resilience4j.circuitbreaker.instances.paymentProvider.wait-duration-in-open-state=2s",
        "resilience4j.circuitbreaker.instances.paymentProvider.permitted-number-of-calls-in-half-open-state=2",
        "resilience4j.retry.instances.paymentProvider.wait-duration=50ms",
        "spring.datasource.hikari.maximum-pool-size=20",
        // Locking tests assert exact 202/409 outcomes; a slow CI box must queue, not shed (503 is tested separately).
        "spring.datasource.hikari.connection-timeout=15000",
        "outbox.max-attempts=2",
        "outbox.base-backoff=10ms",
        "outbox.max-backoff=20ms",
        "booking.reconcile-initial-delay=0s"
})
public abstract class AbstractReservationIT {

    protected static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withCommand("postgres", "-c", "max_connections=100");
    protected static final WireMockServer PROVIDER =
            new WireMockServer(WireMockConfiguration.options().dynamicPort().globalTemplating(true));
    protected static final WireMockServer NOTIFICATIONS = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    static {
        POSTGRES.start();
        PROVIDER.start();
        NOTIFICATIONS.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("payment.provider.base-url", PROVIDER::baseUrl);
        r.add("notification.base-url", NOTIFICATIONS::baseUrl);
        r.add("cinema.jwt.secret", () -> TestJwt.SECRET);
    }

    @Autowired
    protected TestRestTemplate http;
    @Autowired
    protected JdbcTemplate jdbc;
    @Autowired
    protected CircuitBreakerRegistry breakers;

    protected final ProviderStubs provider = new ProviderStubs(PROVIDER);

    @Autowired
    @Qualifier("sagaExecutor")
    protected ThreadPoolTaskExecutor sagaExecutor;

    /** Async saga steps from a previous test must finish before we wipe tables, or cleanup races them. */
    protected void awaitSagaIdle() {
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(20))
                .until(() -> sagaExecutor.getActiveCount() == 0
                        && sagaExecutor.getThreadPoolExecutor().getQueue().isEmpty());
    }

    @BeforeEach
    void resetState() {
        awaitSagaIdle();
        PROVIDER.resetAll();
        NOTIFICATIONS.resetAll();
        breakers.getAllCircuitBreakers().forEach(cb -> cb.reset());
        jdbc.execute("UPDATE screening_seat SET status='FREE', reservation_id=NULL, held_until=NULL WHERE status <> 'FREE'");
        jdbc.execute("DELETE FROM reservation_transition; DELETE FROM reservation_seat; DELETE FROM payment_attempt;"
                + " DELETE FROM payment; DELETE FROM idempotency_record; DELETE FROM outbox_event;"
                + " DELETE FROM processed_webhook; DELETE FROM reservation;");
    }

    protected UUID user(int n) {
        return jdbc.queryForObject("SELECT id FROM app_user WHERE email = ?", UUID.class, "user" + n + "@example.com");
    }

    protected UUID futureScreening() {
        return jdbc.queryForObject(
                "SELECT id FROM screening WHERE starts_at > now() + interval '1 day' ORDER BY id LIMIT 1", UUID.class);
    }

    protected List<UUID> seats(UUID screeningId, int count) {
        return jdbc.queryForList("SELECT seat_id FROM screening_seat WHERE screening_id = ? ORDER BY seat_label LIMIT ?",
                UUID.class, screeningId, count);
    }

    protected HttpHeaders headers(UUID userId, String idempotencyKey) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(TestJwt.token(userId));
        h.setContentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            h.set("Idempotency-Key", idempotencyKey);
        }
        return h;
    }

    protected ResponseEntity<JsonNode> reserve(UUID userId, String key, UUID screeningId, List<UUID> seatIds) {
        return reserve(userId, key, screeningId, seatIds, "tok_visa");
    }

    protected ResponseEntity<JsonNode> reserve(UUID userId, String key, UUID screeningId, List<UUID> seatIds, String token) {
        String seatsJson = seatIds.stream().map(id -> "\"" + id + "\"").reduce((a, b) -> a + "," + b).orElse("");
        String body = "{\"screeningId\":\"" + screeningId + "\",\"seatIds\":[" + seatsJson + "],\"paymentToken\":\""
                + token + "\"}";
        return http.exchange("/api/v1/reservations", HttpMethod.POST, new HttpEntity<>(body, headers(userId, key)),
                JsonNode.class);
    }

    protected JsonNode getReservation(UUID userId, UUID reservationId) {
        return http.exchange("/api/v1/reservations/" + reservationId, HttpMethod.GET,
                new HttpEntity<>(headers(userId, null)), JsonNode.class).getBody();
    }

    protected String status(UUID reservationId) {
        return jdbc.queryForObject("SELECT status FROM reservation WHERE id = ?", String.class, reservationId);
    }

    protected String paymentStatus(UUID reservationId) {
        return jdbc.queryForObject("SELECT status FROM payment WHERE reservation_id = ?", String.class, reservationId);
    }

    protected void awaitStatus(UUID reservationId, String expected) {
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50))
                .until(() -> expected.equals(status(reservationId)));
    }

    /** Makes every payment awaiting reconciliation due now (instead of waiting for its backoff). */
    protected void makeReconciliationDue() {
        jdbc.update("UPDATE payment SET next_reconcile_at = now() WHERE next_reconcile_at IS NOT NULL");
    }

    protected UUID reserveAndGetId(int userN, List<UUID> seatIds) {
        ResponseEntity<JsonNode> r = reserve(user(userN), key(), seatScreening(seatIds.get(0)), seatIds);
        if (r.getStatusCode().value() != 202) {
            throw new IllegalStateException("Reservation failed: " + r);
        }
        return UUID.fromString(r.getBody().get("id").asText());
    }

    protected UUID seatScreening(UUID seatId) {
        return futureScreening();
    }

    protected static String key() {
        return "key-" + UUID.randomUUID();
    }
}
