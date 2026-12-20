package com.cinema.reservation.it;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;

import com.cinema.reservation.scheduler.HoldExpiryJob;
import com.cinema.reservation.scheduler.PaymentReconciler;
import com.cinema.reservation.scheduler.SagaRecoveryJob;
import com.cinema.reservation.support.AbstractReservationIT;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.http.Fault;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;

/** Crash and lost-message scenarios: the saga must always converge to a consistent, compensated state. */
class FailureRecoveryIT extends AbstractReservationIT {

    @Autowired
    SagaRecoveryJob recoveryJob;
    @Autowired
    PaymentReconciler reconciler;
    @Autowired
    HoldExpiryJob expiryJob;

    private UUID reserveWithAuthorizeOutcomeUnknown(int userN) {
        provider.authorizeFault(Fault.CONNECTION_RESET_BY_PEER);
        UUID screening = futureScreening();
        ResponseEntity<JsonNode> r = reserve(user(userN), key(), screening, seats(screening, 1));
        UUID id = UUID.fromString(r.getBody().get("id").asText());
        awaitStatus(id, "PAYMENT_UNKNOWN");
        return id;
    }

    @Test
    void instanceCrashMidAuthorizationIsRecoveredFromProviderTruth() {
        // A reservation left PAYMENT_PENDING / AUTH_PENDING by a crashed instance (simulated by rewinding state)
        provider.authorizeStatus(429); // not attempted -> stays SEATS_HELD, a clean base state
        UUID screening = futureScreening();
        UUID id = UUID.fromString(reserve(user(40), key(), screening, seats(screening, 1)).getBody().get("id").asText());
        awaitStatus(id, "SEATS_HELD");
        awaitSagaIdle();
        jdbc.update("UPDATE reservation SET status = 'PAYMENT_PENDING' WHERE id = ?", id);
        jdbc.update("UPDATE payment SET status = 'AUTH_PENDING', updated_at = now() - interval '5 minutes'"
                + " WHERE reservation_id = ?", id);
        // ...meanwhile the provider did authorize it before we crashed
        provider.lookupReturns(id.toString(), "pay_crash", "AUTHORIZED");
        provider.captureOk();

        recoveryJob.recoverStaleInFlightCalls();
        assertThat(status(id)).isEqualTo("PAYMENT_UNKNOWN");
        reconciler.run();

        awaitStatus(id, "COMPLETED");
        PROVIDER.verify(1, postRequestedFor(urlPathEqualTo("/v1/payments/pay_crash/capture")));
    }

    @Test
    void capturedButNotConfirmedBeforeCrashIsCompletedByRecoveryJob() {
        provider.happyPath();
        UUID screening = futureScreening();
        UUID id = UUID.fromString(reserve(user(41), key(), screening, seats(screening, 1)).getBody().get("id").asText());
        awaitStatus(id, "COMPLETED");
        awaitSagaIdle();
        // Rewind to "payment captured, process died before the confirm transaction"
        jdbc.update("UPDATE reservation SET status = 'PAYMENT_CAPTURED', next_action_at = now() - interval '1 second'"
                + " WHERE id = ?", id);
        jdbc.update("UPDATE screening_seat SET status = 'HELD', held_until = now() + interval '5 minutes'"
                + " WHERE reservation_id = ?", id);
        jdbc.update("UPDATE reservation_seat SET confirmed = false WHERE reservation_id = ?", id);
        jdbc.update("DELETE FROM outbox_event WHERE aggregate_id = ?", id);

        recoveryJob.run();

        awaitStatus(id, "COMPLETED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE aggregate_id = ?", Integer.class, id))
                .isEqualTo(1);
    }

    @Test
    void paymentCapturedAfterHoldExpiredIsRefunded() {
        UUID id = reserveWithAuthorizeOutcomeUnknown(42);
        UUID seat = jdbc.queryForObject("SELECT seat_id FROM reservation_seat WHERE reservation_id = ?", UUID.class, id);
        jdbc.update("UPDATE reservation SET held_until = now() - interval '1 second' WHERE id = ?", id);

        expiryJob.expireBatch();
        assertThat(status(id)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("SELECT status FROM screening_seat WHERE seat_id = ? AND reservation_id IS NULL"
                + " AND screening_id = ?", String.class, seat, futureScreening())).isEqualTo("FREE");

        // The "lost" authorization was in fact captured by the provider
        provider.lookupReturns(id.toString(), "pay_late", "CAPTURED");
        provider.refundOk();
        reconciler.run();
        assertThat(status(id)).isEqualTo("REFUND_PENDING");
        makeReconciliationDue();
        reconciler.run();

        assertThat(status(id)).isEqualTo("REFUNDED");
        assertThat(paymentStatus(id)).isEqualTo("REFUNDED");
        PROVIDER.verify(1, postRequestedFor(urlPathEqualTo("/v1/payments/pay_late/refunds"))
                .withHeader("Idempotency-Key", equalTo(id + ":refund")));
    }

    @Test
    void authorizationDiscoveredAfterExpiryIsVoided() {
        UUID id = reserveWithAuthorizeOutcomeUnknown(43);
        jdbc.update("UPDATE reservation SET held_until = now() - interval '1 second' WHERE id = ?", id);
        expiryJob.expireBatch();

        provider.lookupReturns(id.toString(), "pay_void", "AUTHORIZED");
        provider.cancelOk();
        reconciler.run();
        assertThat(paymentStatus(id)).isEqualTo("VOID_PENDING");
        makeReconciliationDue();
        reconciler.run();

        assertThat(paymentStatus(id)).isEqualTo("VOIDED");
        assertThat(status(id)).isEqualTo("EXPIRED");
        PROVIDER.verify(1, postRequestedFor(urlPathEqualTo("/v1/payments/pay_void/cancel")));
    }

    @Test
    void providerOutageKeepsPaymentsUnknownThenRecoveryCompletesThem() {
        UUID id = reserveWithAuthorizeOutcomeUnknown(44);
        provider.authorizeStatus(503); // full outage: lookups fail too (no stub -> 404 would mean "not found", so stub 503)
        PROVIDER.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(urlPathEqualTo("/v1/payments"))
                .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(503)));

        reconciler.run();
        assertThat(status(id)).isEqualTo("PAYMENT_UNKNOWN");
        assertThat(jdbc.queryForObject("SELECT reconcile_attempts FROM payment WHERE reservation_id = ?", Integer.class, id))
                .isEqualTo(1);

        // Provider back: it never received the authorization, so we retry it (same key) and finish
        breakers.getAllCircuitBreakers().forEach(cb -> cb.reset());
        PROVIDER.resetAll();
        provider.lookupNotFound(id.toString());
        provider.authorizeOk();
        provider.captureOk();
        makeReconciliationDue();
        reconciler.run();

        awaitStatus(id, "COMPLETED");
    }

    @Test
    void failedRefundIsRetriedWithBackoffUntilItSucceeds() {
        provider.happyPath();
        UUID screening = futureScreening();
        UUID id = UUID.fromString(reserve(user(45), key(), screening, seats(screening, 1)).getBody().get("id").asText());
        awaitStatus(id, "COMPLETED");
        provider.refundFails();
        http.exchange("/api/v1/reservations/" + id + "/cancel", org.springframework.http.HttpMethod.POST,
                new org.springframework.http.HttpEntity<>(headers(user(45), null)), JsonNode.class);

        reconciler.run();
        assertThat(status(id)).isEqualTo("REFUND_PENDING");
        assertThat(jdbc.queryForObject("SELECT next_reconcile_at > now() FROM payment WHERE reservation_id = ?",
                Boolean.class, id)).as("backed off").isTrue();

        provider.refundOk();
        makeReconciliationDue();
        reconciler.run();
        assertThat(status(id)).isEqualTo("REFUNDED");
        assertThat(PROVIDER.findAll(postRequestedFor(urlPathMatching("/v1/payments/.*/refunds"))).stream()
                .map(r -> r.getHeader("Idempotency-Key")).distinct().toList()).isEqualTo(List.of(id + ":refund"));
    }
}
