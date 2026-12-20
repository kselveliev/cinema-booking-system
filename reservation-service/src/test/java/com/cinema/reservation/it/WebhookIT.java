package com.cinema.reservation.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.cinema.common.security.WebhookSignature;
import com.cinema.reservation.scheduler.HoldExpiryJob;
import com.cinema.reservation.support.AbstractReservationIT;
import com.cinema.reservation.support.ProviderStubs;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.http.Fault;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

class WebhookIT extends AbstractReservationIT {

    @Autowired
    HoldExpiryJob expiryJob;

    private UUID unknownReservation(int userN) {
        provider.authorizeFault(Fault.CONNECTION_RESET_BY_PEER);
        UUID screening = futureScreening();
        UUID id = UUID.fromString(reserve(user(userN), key(), screening, seats(screening, 1)).getBody().get("id").asText());
        awaitStatus(id, "PAYMENT_UNKNOWN");
        awaitSagaIdle();
        return id;
    }

    private ResponseEntity<JsonNode> sendWebhook(String eventId, String type, UUID reservationId, String status, String secret) {
        String body = "{\"eventId\":\"" + eventId + "\",\"eventType\":\"" + type + "\",\"payment\":"
                + ProviderStubs.paymentJson("pay_wh", reservationId.toString(), status) + "}";
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set(WebhookSignature.HEADER, WebhookSignature.sign(secret, Instant.now(), body));
        return http.exchange("/api/v1/payments/webhooks", HttpMethod.POST, new HttpEntity<>(body, h), JsonNode.class);
    }

    @Test
    void invalidSignatureIsRejected() {
        UUID id = unknownReservation(60);
        ResponseEntity<JsonNode> r = sendWebhook("evt_bad", "payment.authorized", id, "AUTHORIZED", "wrong-secret");
        assertThat(r.getStatusCode().value()).isEqualTo(401);
        assertThat(status(id)).isEqualTo("PAYMENT_UNKNOWN");
    }

    @Test
    void authorizedWebhookResolvesUnknownPaymentAndSagaCompletes() {
        UUID id = unknownReservation(61);
        provider.captureOk();

        ResponseEntity<JsonNode> r = sendWebhook("evt_1_" + id, "payment.authorized", id, "AUTHORIZED", "test-webhook-secret");

        assertThat(r.getStatusCode().value()).isEqualTo(200);
        awaitStatus(id, "COMPLETED");
    }

    @Test
    void duplicateWebhookIsProcessedOnce() {
        UUID id = unknownReservation(62);
        provider.captureOk();
        String eventId = "evt_dup_" + id;

        JsonNode first = sendWebhook(eventId, "payment.authorized", id, "AUTHORIZED", "test-webhook-secret").getBody();
        JsonNode second = sendWebhook(eventId, "payment.authorized", id, "AUTHORIZED", "test-webhook-secret").getBody();

        assertThat(first.get("status").asText()).isEqualTo("processed");
        assertThat(second.get("status").asText()).isEqualTo("duplicate");
        awaitStatus(id, "COMPLETED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_webhook WHERE event_id = ?", Integer.class, eventId))
                .isEqualTo(1);
    }

    @Test
    void outOfOrderWebhooksNeverMovePaymentBackwards() {
        UUID id = unknownReservation(63);

        sendWebhook("evt_cap_" + id, "payment.captured", id, "CAPTURED", "test-webhook-secret");
        awaitStatus(id, "COMPLETED");
        sendWebhook("evt_auth_" + id, "payment.authorized", id, "AUTHORIZED", "test-webhook-secret"); // late, stale

        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(paymentStatus(id)).isEqualTo("CAPTURED");
    }

    @Test
    void captureWebhookForExpiredReservationTriggersRefund() {
        UUID id = unknownReservation(64);
        jdbc.update("UPDATE reservation SET held_until = now() - interval '1 second' WHERE id = ?", id);
        expiryJob.expireBatch();

        sendWebhook("evt_late_" + id, "payment.captured", id, "CAPTURED", "test-webhook-secret");

        assertThat(status(id)).isEqualTo("REFUND_PENDING");
        assertThat(paymentStatus(id)).isEqualTo("REFUND_PENDING");
    }
}
