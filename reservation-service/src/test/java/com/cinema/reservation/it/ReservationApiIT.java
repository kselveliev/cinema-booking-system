package com.cinema.reservation.it;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;

import com.cinema.reservation.scheduler.OutboxPublisher;
import com.cinema.reservation.scheduler.PaymentReconciler;
import com.cinema.reservation.support.AbstractReservationIT;
import com.cinema.reservation.support.ProviderStubs;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.client.WireMock;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

class ReservationApiIT extends AbstractReservationIT {

    @Autowired
    OutboxPublisher outboxPublisher;
    @Autowired
    PaymentReconciler reconciler;

    @Test
    void happyPathHoldsSeatsPaysConfirmsAndPublishesEvent() {
        provider.happyPath();
        NOTIFICATIONS.stubFor(WireMock.post("/internal/events").willReturn(WireMock.aResponse().withStatus(202)));
        UUID screening = futureScreening();
        List<UUID> seatIds = seats(screening, 2);

        ResponseEntity<JsonNode> response = reserve(user(1), key(), screening, seatIds);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getHeaders().getLocation()).isNotNull();
        assertThat(response.getBody().get("seats")).hasSize(2);
        UUID id = UUID.fromString(response.getBody().get("id").asText());
        awaitStatus(id, "COMPLETED");

        assertThat(paymentStatus(id)).isEqualTo("CAPTURED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM screening_seat WHERE reservation_id = ? AND status = 'BOOKED'",
                Integer.class, id)).isEqualTo(2);
        // The provider received exactly one authorization with our deterministic idempotency key
        PROVIDER.verify(1, postRequestedFor(urlPathEqualTo(ProviderStubs.AUTH_PATH))
                .withHeader("Idempotency-Key", equalTo(id + ":auth")));
        PROVIDER.verify(1, postRequestedFor(urlPathMatching("/v1/payments/.*/capture"))
                .withHeader("Idempotency-Key", equalTo(id + ":capture")));
        // Outbox event committed with the state change, then delivered
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE aggregate_id = ? AND event_type = "
                + "'RESERVATION_COMPLETED'", Integer.class, id)).isEqualTo(1);
        outboxPublisher.publishPending();
        NOTIFICATIONS.verify(1, postRequestedFor(urlPathEqualTo("/internal/events"))
                .withHeader("X-Internal-Token", equalTo("test-internal-token-123")));
        // Full audit trail
        List<String> path = jdbc.queryForList(
                "SELECT to_status FROM reservation_transition WHERE reservation_id = ? ORDER BY id", String.class, id);
        assertThat(path).containsExactly("PENDING", "SEATS_HELD", "PAYMENT_PENDING", "PAYMENT_AUTHORIZED",
                "PAYMENT_CAPTURED", "COMPLETED");
    }

    @Test
    void sameIdempotencyKeyReturnsSameReservationWithoutHoldingAgain() {
        provider.happyPath();
        UUID screening = futureScreening();
        List<UUID> seatIds = seats(screening, 1);
        String key = key();

        ResponseEntity<JsonNode> first = reserve(user(2), key, screening, seatIds);
        ResponseEntity<JsonNode> second = reserve(user(2), key, screening, seatIds);

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(second.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(second.getBody().get("id").asText()).isEqualTo(first.getBody().get("id").asText());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation", Integer.class)).isEqualTo(1);
    }

    @Test
    void reusingIdempotencyKeyWithDifferentBodyIsRejected() {
        provider.happyPath();
        UUID screening = futureScreening();
        List<UUID> twoSeats = seats(screening, 2);
        String key = key();
        reserve(user(3), key, screening, List.of(twoSeats.get(0)));

        ResponseEntity<JsonNode> reused = reserve(user(3), key, screening, List.of(twoSeats.get(1)));

        assertThat(reused.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(reused.getBody().get("type").asText()).endsWith("/idempotency-key-reuse");
    }

    @Test
    void multiSeatRequestIsAllOrNothing() {
        provider.happyPath();
        UUID screening = futureScreening();
        List<UUID> seatIds = seats(screening, 3);
        reserve(user(4), key(), screening, List.of(seatIds.get(2)));   // someone takes the 3rd seat

        ResponseEntity<JsonNode> response = reserve(user(5), key(), screening, seatIds);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().get("type").asText()).endsWith("/seat-unavailable");
        // The first two seats were held inside the transaction, then rolled back: still FREE
        assertThat(jdbc.queryForObject("SELECT count(*) FROM screening_seat WHERE screening_id = ? AND seat_id IN (?, ?)"
                + " AND status = 'FREE'", Integer.class, screening, seatIds.get(0), seatIds.get(1))).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation WHERE user_id = ?", Integer.class, user(5)))
                .isZero();
    }

    @Test
    void invalidInputGetsProblemDetails() {
        UUID screening = futureScreening();
        ResponseEntity<JsonNode> missingKey = reserve(user(6), null, screening, seats(screening, 1));
        assertThat(missingKey.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseEntity<JsonNode> unknownSeat = reserve(user(6), key(), screening, List.of(UUID.randomUUID()));
        assertThat(unknownSeat.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        ResponseEntity<JsonNode> badToken = reserve(user(6), key(), screening, seats(screening, 1), "4111111111111111");
        assertThat(badToken.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseEntity<JsonNode> noAuth = http.exchange("/api/v1/reservations", HttpMethod.POST,
                new HttpEntity<>("{}"), JsonNode.class);
        assertThat(noAuth.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void reservationsAreVisibleOnlyToTheirOwner() {
        provider.happyPath();
        UUID screening = futureScreening();
        UUID id = UUID.fromString(reserve(user(7), key(), screening, seats(screening, 1)).getBody().get("id").asText());

        ResponseEntity<JsonNode> other = http.exchange("/api/v1/reservations/" + id, HttpMethod.GET,
                new HttpEntity<>(headers(user(8), null)), JsonNode.class);

        assertThat(other.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void cancellingACompletedBookingReleasesSeatsAndRefunds() {
        provider.happyPath();
        UUID screening = futureScreening();
        UUID seat = seats(screening, 1).get(0);
        UUID id = UUID.fromString(reserve(user(9), key(), screening, List.of(seat)).getBody().get("id").asText());
        awaitStatus(id, "COMPLETED");

        ResponseEntity<JsonNode> cancel = http.exchange("/api/v1/reservations/" + id + "/cancel", HttpMethod.POST,
                new HttpEntity<>(headers(user(9), null)), JsonNode.class);
        assertThat(cancel.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(cancel.getBody().get("status").asText()).isEqualTo("REFUND_PENDING");
        assertThat(jdbc.queryForObject("SELECT status FROM screening_seat WHERE seat_id = ? AND screening_id = ?",
                String.class, seat, screening)).isEqualTo("FREE");

        reconciler.run();

        assertThat(status(id)).isEqualTo("REFUNDED");
        assertThat(paymentStatus(id)).isEqualTo("REFUNDED");
        PROVIDER.verify(1, postRequestedFor(urlPathMatching("/v1/payments/.*/refunds"))
                .withHeader("Idempotency-Key", equalTo(id + ":refund")));
        // the freed seat can be booked again (confirmed flag cleared -> partial unique index allows it)
        assertThat(reserve(user(10), key(), screening, List.of(seat)).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }
}
