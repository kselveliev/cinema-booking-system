package com.cinema.mockpaymentprovider;

import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.cinema.common.security.WebhookSignature;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("dev-failure-injection")
class ProviderIT extends AbstractProviderIT {

    @Autowired
    TestRestTemplate http;
    @Autowired
    JdbcTemplate jdbc;

    @AfterEach
    void resetFailureMode() {
        http.exchange("/admin/reset", HttpMethod.POST, new HttpEntity<>(headers(null)), JsonNode.class);
    }

    ResponseEntity<JsonNode> authorize(String key, String reference, long amount, String token) {
        String body = "{\"merchantReference\":\"" + reference + "\",\"amountMinor\":" + amount
                + ",\"currency\":\"EUR\",\"paymentToken\":\"" + token + "\"}";
        return http.exchange("/v1/payments/authorizations", HttpMethod.POST, new HttpEntity<>(body, headers(key)), JsonNode.class);
    }

    ResponseEntity<JsonNode> post(String path, String key) {
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(headers(key)), JsonNode.class);
    }

    @Test
    void sameIdempotencyKeyReplaysTheOriginalResponse() {
        String ref = UUID.randomUUID().toString();
        ResponseEntity<JsonNode> first = authorize(ref + ":auth", ref, 1500, "tok_visa");
        ResponseEntity<JsonNode> again = authorize(ref + ":auth", ref, 1500, "tok_visa");

        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(again.getStatusCode().value()).isEqualTo(201);
        assertThat(again.getBody().get("paymentId")).isEqualTo(first.getBody().get("paymentId"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM provider_payment WHERE merchant_reference = ?", Integer.class, ref))
                .isEqualTo(1);
    }

    @Test
    void newKeyForSameMerchantReferenceNeverCreatesASecondCharge() {
        String ref = UUID.randomUUID().toString();
        ResponseEntity<JsonNode> first = authorize("key-one-" + ref, ref, 1500, "tok_visa");
        ResponseEntity<JsonNode> second = authorize("key-two-" + ref, ref, 1500, "tok_visa");

        assertThat(second.getBody().get("paymentId")).isEqualTo(first.getBody().get("paymentId"));
    }

    @Test
    void keyReusedWithDifferentBodyIsRejected() {
        String ref = UUID.randomUUID().toString();
        authorize(ref + ":auth", ref, 1500, "tok_visa");
        ResponseEntity<JsonNode> conflict = authorize(ref + ":auth", ref, 9999, "tok_visa");

        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        assertThat(conflict.getBody().get("error").asText()).isEqualTo("idempotency_conflict");
    }

    @Test
    void concurrentRequestsWithSameKeyProduceOnePayment() throws Exception {
        String ref = UUID.randomUUID().toString();
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResponseEntity<JsonNode>>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(10)) {
            for (int i = 0; i < 10; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return authorize(ref + ":auth", ref, 1500, "tok_visa");
                }));
            }
            start.countDown();
            for (Future<ResponseEntity<JsonNode>> f : results) {
                assertThat(f.get().getStatusCode().value()).isEqualTo(201);
            }
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM provider_payment WHERE merchant_reference = ?", Integer.class, ref))
                .isEqualTo(1);
    }

    @Test
    void captureRefundLifecycleIsIdempotentAndStateChecked() {
        String ref = UUID.randomUUID().toString();
        String id = authorize(ref + ":auth", ref, 1500, "tok_visa").getBody().get("paymentId").asText();

        assertThat(post("/v1/payments/" + id + "/capture", ref + ":capture").getBody().get("status").asText()).isEqualTo("CAPTURED");
        assertThat(post("/v1/payments/" + id + "/capture", ref + ":capture").getBody().get("status").asText()).isEqualTo("CAPTURED");
        ResponseEntity<JsonNode> cancelAfterCapture = post("/v1/payments/" + id + "/cancel", ref + ":void");
        assertThat(cancelAfterCapture.getStatusCode().value()).isEqualTo(409);
        assertThat(cancelAfterCapture.getBody().get("error").asText()).isEqualTo("invalid_state");
        assertThat(post("/v1/payments/" + id + "/refunds", ref + ":refund").getBody().get("status").asText()).isEqualTo("REFUNDED");

        JsonNode lookup = http.exchange("/v1/payments?merchantReference=" + ref, HttpMethod.GET,
                new HttpEntity<>(headers(null)), JsonNode.class).getBody();
        assertThat(lookup.get("status").asText()).isEqualTo("REFUNDED");
    }

    @Test
    void declineTokenIsDeclinedAndVisibleInStatusLookup() {
        String ref = UUID.randomUUID().toString();
        ResponseEntity<JsonNode> declined = authorize(ref + ":auth", ref, 1500, "tok_decline");
        assertThat(declined.getStatusCode().value()).isEqualTo(402);
        JsonNode lookup = http.exchange("/v1/payments?merchantReference=" + ref, HttpMethod.GET,
                new HttpEntity<>(headers(null)), JsonNode.class).getBody();
        assertThat(lookup.get("status").asText()).isEqualTo("DECLINED");
    }

    @Test
    void webhooksAreDeliveredWithAValidSignature() {
        String ref = UUID.randomUUID().toString();
        authorize(ref + ":auth", ref, 1500, "tok_visa");

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> MERCHANT.verify(postRequestedFor(urlEqualTo("/webhooks"))
                .withRequestBody(matching(".*" + ref + ".*"))));
        LoggedRequest request = MERCHANT.findAll(postRequestedFor(urlEqualTo("/webhooks"))
                .withRequestBody(matching(".*" + ref + ".*"))).get(0);
        assertThat(WebhookSignature.verify(request.getHeader(WebhookSignature.HEADER), request.getBodyAsString(),
                "test-webhook-secret", Instant.now(), Duration.ofMinutes(5))).isTrue();
    }

    @Test
    void lostResponseModeChargesButFailsTheResponse() {
        setMode("{\"mode\":\"LOST_RESPONSE\",\"delayMs\":100,\"operations\":[\"AUTHORIZE\"]}");
        String ref = UUID.randomUUID().toString();

        ResponseEntity<JsonNode> response = authorize(ref + ":auth", ref, 1500, "tok_visa");

        assertThat(response.getStatusCode().value()).isEqualTo(504);
        JsonNode lookup = http.exchange("/v1/payments?merchantReference=" + ref, HttpMethod.GET,
                new HttpEntity<>(headers(null)), JsonNode.class).getBody();
        assertThat(lookup.get("status").asText()).as("the payment exists although the client saw an error")
                .isEqualTo("AUTHORIZED");
    }

    @Test
    void outageModeFailsEveryEndpointUntilReset() {
        setMode("{\"mode\":\"OUTAGE\"}");
        assertThat(authorize("k-" + UUID.randomUUID(), UUID.randomUUID().toString(), 100, "tok_visa").getStatusCode().value())
                .isEqualTo(503);
        resetFailureMode();
        assertThat(authorize("k-" + UUID.randomUUID(), UUID.randomUUID().toString(), 100, "tok_visa").getStatusCode().value())
                .isEqualTo(201);
    }

    @Test
    void missingApiKeyIsRejected() {
        HttpHeaders h = new HttpHeaders();
        h.set("Idempotency-Key", "k-12345678");
        ResponseEntity<JsonNode> r = http.exchange("/v1/payments/authorizations", HttpMethod.POST, new HttpEntity<>("{}", h),
                JsonNode.class);
        assertThat(r.getStatusCode().value()).isEqualTo(401);
    }

    private void setMode(String json) {
        ResponseEntity<JsonNode> r = http.exchange("/admin/failure-mode", HttpMethod.POST, new HttpEntity<>(json, headers(null)),
                JsonNode.class);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
    }
}
