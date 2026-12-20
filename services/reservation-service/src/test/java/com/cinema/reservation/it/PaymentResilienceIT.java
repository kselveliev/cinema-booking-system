package com.cinema.reservation.it;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;

import com.cinema.reservation.client.PaymentProviderClient;
import com.cinema.reservation.client.ProviderResult;
import com.cinema.reservation.model.PaymentRow;
import com.cinema.reservation.model.PaymentStatus;
import com.cinema.reservation.scheduler.PaymentReconciler;
import com.cinema.reservation.support.AbstractReservationIT;
import com.cinema.reservation.support.ProviderStubs;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;

/** Resilience4j behavior around the payment provider, against WireMock faults and real PostgreSQL. */
class PaymentResilienceIT extends AbstractReservationIT {

    @Autowired
    PaymentReconciler reconciler;
    @Autowired
    PaymentProviderClient client;
    @Autowired
    BulkheadRegistry bulkheads;

    private UUID reserveOneSeat(int userN) {
        UUID screening = futureScreening();
        List<UUID> seat = jdbc.queryForList("SELECT seat_id FROM screening_seat WHERE screening_id = ? AND status = 'FREE'"
                + " ORDER BY seat_label LIMIT 1", UUID.class, screening);
        ResponseEntity<JsonNode> r = reserve(user(userN), key(), screening, seat);
        assertThat(r.getStatusCode().value()).as(String.valueOf(r.getBody())).isEqualTo(202);
        return UUID.fromString(r.getBody().get("id").asText());
    }

    @Test
    void declinedPaymentFailsTheReservationReleasesSeatsAndIsNotRetried() {
        provider.authorizeDeclined();
        UUID id = reserveOneSeat(20);

        awaitStatus(id, "FAILED");

        assertThat(paymentStatus(id)).isEqualTo("DECLINED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM screening_seat WHERE reservation_id = ?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT failure_reason FROM reservation WHERE id = ?", String.class, id))
                .contains("declined");
        PROVIDER.verify(1, postRequestedFor(urlPathEqualTo(ProviderStubs.AUTH_PATH))); // a decline is final: no retry
        PROVIDER.verify(0, postRequestedFor(urlPathMatching("/v1/payments/.*/capture")));
    }

    @Test
    void transientErrorIsRetriedWithTheSameIdempotencyKey() {
        PROVIDER.stubFor(post(urlPathEqualTo(ProviderStubs.AUTH_PATH)).inScenario("flaky")
                .whenScenarioStateIs(Scenario.STARTED).willSetStateTo("recovered")
                .willReturn(aResponse().withStatus(503)));
        PROVIDER.stubFor(post(urlPathEqualTo(ProviderStubs.AUTH_PATH)).inScenario("flaky")
                .whenScenarioStateIs("recovered")
                .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                        .withBody(ProviderStubs.paymentJson("pay_retry", "ref", "AUTHORIZED"))));
        provider.captureOk();

        UUID id = reserveOneSeat(21);

        awaitStatus(id, "COMPLETED");
        PROVIDER.verify(2, postRequestedFor(urlPathEqualTo(ProviderStubs.AUTH_PATH))
                .withHeader("Idempotency-Key", equalTo(id + ":auth")));
    }

    @Test
    void timeoutIsTreatedAsUnknownAndResolvedByReconciliationWithoutDoubleCharging() {
        provider.authorizeDelayedMs(1_500); // > 500ms read timeout: the provider processes, we never see the answer
        provider.captureOk();
        long start = System.nanoTime();
        UUID id = reserveOneSeat(22);

        awaitStatus(id, "PAYMENT_UNKNOWN");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("bounded by the overall deadline")
                .isLessThan(Duration.ofSeconds(6));
        assertThat(paymentStatus(id)).isEqualTo("UNKNOWN");
        List<String> path = jdbc.queryForList("SELECT to_status FROM reservation_transition WHERE reservation_id = ?",
                String.class, id);
        assertThat(path).doesNotContain("FAILED");

        provider.lookupReturns(id.toString(), "pay_late", "AUTHORIZED");
        reconciler.run();

        awaitStatus(id, "COMPLETED");
        PROVIDER.verify(1, postRequestedFor(urlPathEqualTo("/v1/payments/pay_late/capture")));
    }

    @Test
    void connectionResetThenProviderHasNoRecordRetriesAuthorizationSafely() {
        provider.authorizeFault(Fault.CONNECTION_RESET_BY_PEER);
        UUID id = reserveOneSeat(23);
        awaitStatus(id, "PAYMENT_UNKNOWN");

        provider.lookupNotFound(id.toString());
        provider.authorizeOk();
        provider.captureOk();
        reconciler.run();

        awaitStatus(id, "COMPLETED");
        // every attempt, before and after reconciliation, used the same key: the provider dedupes them
        PROVIDER.verify(postRequestedFor(urlPathEqualTo(ProviderStubs.AUTH_PATH))
                .withHeader("Idempotency-Key", equalTo(id + ":auth")));
        assertThat(PROVIDER.findAll(postRequestedFor(urlPathEqualTo(ProviderStubs.AUTH_PATH))).stream()
                .map(r -> r.getHeader("Idempotency-Key")).distinct()).containsExactly(id + ":auth");
    }

    @Test
    void circuitBreakerOpensFailsFastAndRecoversThroughHalfOpen() {
        CircuitBreaker breaker = breakers.circuitBreaker(PaymentProviderClient.RESILIENCE_NAME);
        List<CircuitBreaker.State> transitions = Collections.synchronizedList(new ArrayList<>());
        breaker.getEventPublisher().onStateTransition(e -> transitions.add(e.getStateTransition().getToState()));
        provider.authorizeStatus(503);

        reserveOneSeat(24);  // 3 attempts -> 3 failures
        reserveOneSeat(25);  // 6 recorded failures: window 6, min 6, threshold 80% -> OPEN
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> breaker.getState() == CircuitBreaker.State.OPEN);

        // Fail fast at the edge: no seat is held for a booking we cannot pay for
        UUID screening = futureScreening();
        ResponseEntity<JsonNode> rejected = reserve(user(26), key(), screening, seats(screening, 1));
        assertThat(rejected.getStatusCode().value()).isEqualTo(503);
        assertThat(rejected.getHeaders().getFirst("Retry-After")).isEqualTo("15");
        assertThat(rejected.getBody().get("type").asText()).endsWith("/payments-unavailable");

        // Provider recovers; after the open-state wait the breaker lets trial calls through
        provider.happyPath();
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5))
                .until(() -> breaker.getState() == CircuitBreaker.State.HALF_OPEN);
        UUID recovered = reserveOneSeat(27);
        awaitStatus(recovered, "COMPLETED");

        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(transitions).containsSubsequence(CircuitBreaker.State.OPEN, CircuitBreaker.State.HALF_OPEN,
                CircuitBreaker.State.CLOSED);
    }

    @Test
    void bulkheadCapsConcurrentProviderCallsAndRejectsTheRestWithoutCallingTheProvider() throws Exception {
        Bulkhead bulkhead = bulkheads.bulkhead(PaymentProviderClient.RESILIENCE_NAME);
        BulkheadConfig original = bulkhead.getBulkheadConfig();
        bulkhead.changeConfig(BulkheadConfig.custom().maxConcurrentCalls(2).maxWaitDuration(Duration.ZERO).build());
        try {
            PROVIDER.stubFor(post(urlPathEqualTo(ProviderStubs.AUTH_PATH)).willReturn(aResponse().withStatus(201)
                    .withHeader("Content-Type", "application/json").withFixedDelay(300)
                    .withBody(ProviderStubs.paymentJson("pay_b", "ref", "AUTHORIZED"))));
            CountDownLatch start = new CountDownLatch(1);
            List<Future<ProviderResult>> results = new ArrayList<>();
            try (ExecutorService pool = Executors.newFixedThreadPool(10)) {
                for (int i = 0; i < 10; i++) {
                    PaymentRow row = new PaymentRow(UUID.randomUUID(), UUID.randomUUID(), PaymentStatus.AUTH_PENDING, null,
                            1200, "EUR", 0, null);
                    results.add(pool.submit(() -> {
                        start.await();
                        return client.authorize(row, "tok_visa");
                    }));
                }
                start.countDown();
                long success = 0;
                long rejected = 0;
                for (Future<ProviderResult> f : results) {
                    ProviderResult r = f.get();
                    if (r instanceof ProviderResult.Success) {
                        success++;
                    } else if (r instanceof ProviderResult.NotAttempted n && n.reason().contains("Bulkhead")) {
                        rejected++;
                    }
                }
                assertThat(success).isEqualTo(2);
                assertThat(rejected).isEqualTo(8);
            }
            PROVIDER.verify(2, postRequestedFor(urlPathEqualTo(ProviderStubs.AUTH_PATH)));
        } finally {
            bulkhead.changeConfig(original);
        }
    }

    @Test
    void permanentCaptureRejectionVoidsTheAuthorizationAndFailsTheReservation() {
        provider.authorizeOk();
        provider.captureRejected();
        provider.cancelOk();
        UUID id = reserveOneSeat(28);

        awaitStatus(id, "FAILED");
        assertThat(paymentStatus(id)).isEqualTo("VOID_PENDING");
        reconciler.run();

        assertThat(paymentStatus(id)).isEqualTo("VOIDED");
        PROVIDER.verify(1, postRequestedFor(urlPathMatching("/v1/payments/.*/cancel"))
                .withHeader("Idempotency-Key", equalTo(id + ":void")));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM screening_seat WHERE reservation_id = ?", Integer.class, id)).isZero();
    }
}
