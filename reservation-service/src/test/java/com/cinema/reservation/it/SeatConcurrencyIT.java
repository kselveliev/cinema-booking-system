package com.cinema.reservation.it;

import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.cinema.reservation.scheduler.HoldExpiryJob;
import com.cinema.reservation.service.BookingSaga;
import com.cinema.reservation.service.PaymentOutcomeApplier;
import com.cinema.reservation.support.AbstractReservationIT;
import com.cinema.reservation.support.ProviderStubs;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;

/**
 * Concurrency tests against real PostgreSQL. All threads are released at once by a latch, so the conditional
 * updates genuinely race. Assertions are made on database invariants, not only on HTTP responses.
 */
class SeatConcurrencyIT extends AbstractReservationIT {

    @Autowired
    HoldExpiryJob expiryJob;
    @Autowired
    PaymentOutcomeApplier applier;
    @Autowired
    BookingSaga saga;

    @Test
    void hundredUsersRaceForOneSeatAndExactlyOneWins() throws Exception {
        provider.happyPath();
        UUID screening = futureScreening();
        UUID seat = seats(screening, 1).get(0);
        int users = 100;
        CountDownLatch start = new CountDownLatch(1);
        Map<Integer, Integer> statusCounts = new ConcurrentHashMap<>();
        List<String> winners = Collections.synchronizedList(new ArrayList<>());
        List<UUID> userIds = new ArrayList<>();
        for (int i = 1; i <= users; i++) {
            userIds.add(user(100 + i));
        }

        try (ExecutorService pool = Executors.newFixedThreadPool(users)) {
            List<Future<?>> futures = new ArrayList<>();
            for (UUID userId : userIds) {
                futures.add(pool.submit(() -> {
                    start.await();
                    ResponseEntity<JsonNode> r = reserve(userId, key(), screening, List.of(seat));
                    statusCounts.merge(r.getStatusCode().value(), 1, Integer::sum);
                    if (r.getStatusCode().value() == 202) {
                        winners.add(r.getBody().get("id").asText());
                    } else {
                        assertThat(r.getBody().get("type").asText()).matches(".*/seat-(unavailable|contended)");
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }

        assertThat(statusCounts).containsEntry(202, 1).containsEntry(409, users - 1);
        UUID winner = UUID.fromString(winners.get(0));
        awaitStatus(winner, "COMPLETED");
        // Invariants: one owner, one booking, one charge
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT reservation_id) FROM screening_seat WHERE screening_id = ?"
                + " AND seat_id = ? AND status = 'BOOKED'", Integer.class, screening, seat)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment", Integer.class)).isEqualTo(1);
        PROVIDER.verify(1, postRequestedFor(urlPathEqualTo(ProviderStubs.AUTH_PATH)));
    }

    @RepeatedTest(3)
    void overlappingMultiSeatRequestsNeverShareASeatAndAreAllOrNothing() throws Exception {
        provider.happyPath();
        UUID screening = futureScreening();
        List<UUID> pool = seats(screening, 6);
        int users = 40;
        Random random = new Random();
        CountDownLatch start = new CountDownLatch(1);
        Map<String, List<UUID>> requested = new ConcurrentHashMap<>();
        List<UUID> userIds = new ArrayList<>();
        for (int i = 1; i <= users; i++) {
            userIds.add(user(300 + i));
        }

        try (ExecutorService executor = Executors.newFixedThreadPool(users)) {
            List<Future<?>> futures = new ArrayList<>();
            for (UUID userId : userIds) {
                List<UUID> shuffled = new ArrayList<>(pool);
                Collections.shuffle(shuffled, random);
                List<UUID> want = shuffled.subList(0, 2 + random.nextInt(2)); // 2-3 overlapping seats, random order
                futures.add(executor.submit(() -> {
                    start.await();
                    ResponseEntity<JsonNode> r = reserve(userId, key(), screening, want);
                    if (r.getStatusCode().value() == 202) {
                        requested.put(r.getBody().get("id").asText(), want);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }

        assertThat(requested).isNotEmpty();
        // All-or-nothing: each winner owns exactly the seats it asked for; losers own nothing.
        for (Map.Entry<String, List<UUID>> e : requested.entrySet()) {
            List<UUID> owned = jdbc.queryForList("SELECT seat_id FROM screening_seat WHERE reservation_id = ?",
                    UUID.class, UUID.fromString(e.getKey()));
            assertThat(owned).containsExactlyInAnyOrderElementsOf(e.getValue());
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation", Integer.class)).isEqualTo(requested.size());
        // No seat is owned twice (also guaranteed structurally by the PK)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation_seat rs JOIN reservation r ON r.id = rs.reservation_id",
                Integer.class)).isEqualTo(requested.values().stream().mapToInt(List::size).sum());
    }

    /**
     * Expiry job versus capture result for the same reservation, racing. Whatever the interleaving, the outcome is
     * consistent: either COMPLETED with seats BOOKED, or EXPIRED/REFUND_PENDING with seats FREE and compensation
     * scheduled. Never "money taken and seats lost" without a refund, and never BOOKED for an expired reservation.
     */
    @RepeatedTest(5)
    void expiryRacingPaymentConfirmationAlwaysEndsConsistent() throws Exception {
        provider.happyPath();
        UUID screening = futureScreening();
        UUID seat = seats(screening, 1).get(0);
        UUID id = UUID.fromString(reserve(user(400), key(), screening, List.of(seat)).getBody().get("id").asText());
        awaitStatus(id, "COMPLETED");
        // Rewind to "authorized, capture in flight, hold just expired"
        jdbc.update("UPDATE reservation SET status = 'PAYMENT_AUTHORIZED', held_until = now() - interval '1 second' WHERE id = ?", id);
        jdbc.update("UPDATE screening_seat SET status = 'HELD', held_until = now() - interval '1 second' WHERE reservation_id = ?", id);
        jdbc.update("UPDATE reservation_seat SET confirmed = false WHERE reservation_id = ?", id);
        jdbc.update("UPDATE payment SET status = 'CAPTURE_PENDING' WHERE reservation_id = ?", id);
        String pid = jdbc.queryForObject("SELECT provider_payment_id FROM payment WHERE reservation_id = ?", String.class, id);

        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> expiry = pool.submit(() -> {
                start.await();
                expiryJob.expireBatch();
                return null;
            });
            Future<?> capture = pool.submit(() -> {
                start.await();
                applier.applyCaptureResult(id, new com.cinema.reservation.client.ProviderResult.Success(
                        new com.cinema.reservation.client.ProviderModels.ProviderPayment(pid, id.toString(),
                                com.cinema.reservation.client.ProviderModels.ProviderPaymentStatus.CAPTURED, 1200, "EUR")), 1);
                saga.advance(id);
                return null;
            });
            start.countDown();
            expiry.get(10, TimeUnit.SECONDS);
            capture.get(10, TimeUnit.SECONDS);
        }

        String finalStatus = status(id);
        String seatStatus = jdbc.queryForObject("SELECT status FROM screening_seat WHERE screening_id = ? AND seat_id = ?",
                String.class, screening, seat);
        if (finalStatus.equals("COMPLETED")) {
            assertThat(seatStatus).isEqualTo("BOOKED");
            assertThat(paymentStatus(id)).isEqualTo("CAPTURED");
        } else {
            assertThat(finalStatus).isEqualTo("REFUND_PENDING");
            assertThat(seatStatus).isEqualTo("FREE");
            assertThat(paymentStatus(id)).isEqualTo("REFUND_PENDING");
        }
    }
}
