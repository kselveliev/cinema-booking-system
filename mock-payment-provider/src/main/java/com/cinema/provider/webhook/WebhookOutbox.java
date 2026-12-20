package com.cinema.provider.webhook;

import com.cinema.provider.failure.FailureInjector;
import com.cinema.provider.failure.FailureInjector.Operation;
import com.cinema.provider.failure.FailureMode;
import com.cinema.provider.payment.ApiModels.PaymentResponse;
import com.cinema.provider.payment.ProviderPayment;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Enqueues webhook deliveries in the same transaction as the payment change. */
@Component
public class WebhookOutbox {

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;
    private final FailureInjector failures;

    public WebhookOutbox(JdbcClient jdbc, ObjectMapper objectMapper, FailureInjector failures) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.failures = failures;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(ProviderPayment payment, String eventType) {
        String eventId = "evt_" + UUID.randomUUID().toString().replace("-", "");
        String payload;
        try {
            payload = objectMapper.writeValueAsString(Map.of(
                    "eventId", eventId, "eventType", eventType, "payment", PaymentResponse.of(payment)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        int copies = failures.isActive(FailureMode.DUPLICATE_WEBHOOKS, Operation.AUTHORIZE) ? 3 : 1;
        Duration delay = failures.isActive(FailureMode.OUT_OF_ORDER_WEBHOOKS, Operation.AUTHORIZE)
                && "payment.authorized".equals(eventType)
                ? Duration.ofMillis(Math.max(failures.delayMs(), 3_000))
                // During a lost-response incident the webhook channel is degraded too: the merchant must reconcile.
                : failures.isActive(FailureMode.LOST_RESPONSE, Operation.AUTHORIZE) ? Duration.ofSeconds(60)
                : Duration.ZERO;
        for (int i = 0; i < copies; i++) {
            jdbc.sql("""
                            INSERT INTO webhook_delivery (id, event_id, event_type, payment_id, payload, next_attempt_at)
                            VALUES (:id, :evt, :type, :pid, :payload, now() + make_interval(secs => :delay))
                            """)
                    .param("id", UUID.randomUUID()).param("evt", eventId).param("type", eventType)
                    .param("pid", payment.getId()).param("payload", payload)
                    .param("delay", delay.toMillis() / 1000.0)
                    .update();
        }
    }
}
