package com.cinema.moviesearch;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.http.Fault;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MovieSearchIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withCommand("postgres", "-c", "max_connections=50")
            .withInitScript("init-trgm.sql");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final WireMockServer RESERVATION = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    static {
        RESERVATION.start();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.data.redis.host", REDIS::getHost);
        r.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        r.add("catalog.reservation-service.base-url", RESERVATION::baseUrl);
        r.add("cinema.jwt.secret", () -> "test-secret-test-secret-test-secret-123");
        r.add("cinema.internal-api.token", () -> "test-internal-token-123");
    }

    @AfterAll
    static void stopWireMock() {
        RESERVATION.stop();
    }

    @Autowired
    TestRestTemplate http;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    CircuitBreakerRegistry breakers;

    @BeforeEach
    void reset() {
        RESERVATION.resetAll();
        breakers.getAllCircuitBreakers().forEach(cb -> cb.reset());
        if (REDIS.isRunning()) {
            redis.getConnectionFactory().getConnection().serverCommands().flushAll();
        }
    }

    @Test
    void searchFindsMoviesCaseInsensitivelyAndCachesTheResult() {
        ResponseEntity<JsonNode> response = http.getForEntity("/api/v1/movies?name=HORIZON", JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("items").get(0).get("title").asText()).isEqualTo("The Last Horizon");
        assertThat(redis.keys("movies:search:*")).isNotEmpty();
    }

    @Test
    void likeWildcardsInUserInputAreMatchedLiterally() {
        JsonNode body = http.getForObject("/api/v1/movies?name=%25", JsonNode.class);
        assertThat(body.get("totalItems").asLong()).isZero();
    }

    @Test
    void screeningsForTodayAreListed() {
        JsonNode body = http.getForObject("/api/v1/screenings", JsonNode.class);
        assertThat(body.size()).isEqualTo(30); // 10 halls x 3 screenings
    }

    @Test
    void availabilityServesStaleSnapshotWhenReservationServiceFails() throws Exception {
        UUID screeningId = jdbc.queryForObject("SELECT id FROM screening ORDER BY starts_at DESC LIMIT 1", UUID.class);
        RESERVATION.stubFor(get(urlPathMatching("/internal/screenings/.*/seats")).willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withBody("{\"screeningId\":\"" + screeningId + "\",\"seats\":[{\"seatId\":\"" + UUID.randomUUID()
                        + "\",\"label\":\"A1\",\"status\":\"FREE\",\"priceMinor\":1200,\"currency\":\"EUR\"}]}")));

        JsonNode fresh = http.getForObject("/api/v1/screenings/" + screeningId + "/seats", JsonNode.class);
        assertThat(fresh.get("stale").asBoolean()).isFalse();
        assertThat(fresh.get("availableCount").asInt()).isEqualTo(1);

        // Downstream breaks and the 2s fresh entry expires -> stale snapshot is served instead of an error.
        RESERVATION.stubFor(get(urlPathMatching("/internal/screenings/.*/seats"))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        redis.delete("avail:" + screeningId);

        JsonNode stale = http.getForObject("/api/v1/screenings/" + screeningId + "/seats", JsonNode.class);
        assertThat(stale.get("stale").asBoolean()).isTrue();
        RESERVATION.verify(getRequestedFor(urlPathMatching("/internal/screenings/.*/seats")));
    }

    @Test
    void availabilityReturns503WithRetryAfterWhenNoSnapshotExists() {
        UUID screeningId = jdbc.queryForObject("SELECT id FROM screening ORDER BY starts_at LIMIT 1", UUID.class);
        RESERVATION.stubFor(get(urlPathMatching("/internal/screenings/.*/seats")).willReturn(aResponse().withStatus(503)));

        ResponseEntity<JsonNode> response = http.getForEntity("/api/v1/screenings/" + screeningId + "/seats", JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("2");
        assertThat(response.getBody().get("type").asText()).endsWith("/temporarily-unavailable");
    }

    /** Runs last: restarting the container changes its mapped port. */
    @Test
    @Order(Integer.MAX_VALUE)
    void searchKeepsWorkingWhenRedisIsDown() {
        REDIS.stop();
        try {
            for (int i = 0; i < 10; i++) {
                ResponseEntity<JsonNode> response = http.getForEntity("/api/v1/movies?name=valley", JsonNode.class);
                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(response.getBody().get("items").get(0).get("title").asText()).isEqualTo("Iron Valley");
            }
            // After repeated failures the Redis breaker opens, so we stop paying the Redis timeout per request.
            assertThat(breakers.circuitBreaker("redis").getState().name()).isIn("OPEN", "HALF_OPEN");
        } finally {
            REDIS.start();
        }
    }
}
