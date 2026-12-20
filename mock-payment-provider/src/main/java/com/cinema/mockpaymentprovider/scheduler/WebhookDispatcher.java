package com.cinema.mockpaymentprovider.scheduler;

import com.cinema.common.security.WebhookSignature;
import com.cinema.mockpaymentprovider.service.PaymentService;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Delivers signed webhooks at least once, with exponential backoff. Claims are leased by pushing next_attempt_at
 * forward, so no lock is held during the HTTP call.
 */
@Component
public class WebhookDispatcher {

    private static final Logger log = LoggerFactory.getLogger(WebhookDispatcher.class);
    private static final int MAX_ATTEMPTS = 8;

    record Delivery(UUID id, String eventType, String payload, int attempts) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final RestClient webhookRestClient;
    private final PaymentService payments;
    private final String secret;
    private final Clock clock;
    private final boolean enabled;

    public WebhookDispatcher(JdbcClient jdbc, TransactionTemplate tx, RestClient webhookRestClient, PaymentService payments,
                             @Value("${provider.webhook.secret}") String secret,
                             @Value("${provider.webhook.enabled:true}") boolean enabled, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.webhookRestClient = webhookRestClient;
        this.payments = payments;
        this.secret = secret;
        this.enabled = enabled;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${provider.webhook.poll-interval:500ms}")
    public void dispatch() {
        tx.executeWithoutResult(s -> payments.confirmDuePending());
        if (!enabled) {
            return;
        }
        List<Delivery> batch = tx.execute(s -> jdbc.sql("""
                        UPDATE webhook_delivery w
                        SET attempts = w.attempts + 1,
                            next_attempt_at = now() + make_interval(secs => LEAST(300, power(2, w.attempts)))
                        WHERE w.id IN (SELECT id FROM webhook_delivery
                                       WHERE status = 'PENDING' AND next_attempt_at <= now()
                                       ORDER BY next_attempt_at LIMIT 20 FOR UPDATE SKIP LOCKED)
                        RETURNING w.id, w.event_type, w.payload, w.attempts
                        """)
                .query((rs, i) -> new Delivery(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getInt(4)))
                .list());
        if (batch == null) {
            return;
        }
        for (Delivery d : batch) {
            send(d);
        }
    }

    private void send(Delivery d) {
        try {
            webhookRestClient.post()
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(WebhookSignature.HEADER, WebhookSignature.sign(secret, clock.instant(), d.payload()))
                    .body(d.payload())
                    .retrieve()
                    .toBodilessEntity();
            jdbc.sql("UPDATE webhook_delivery SET status = 'DELIVERED', delivered_at = now() WHERE id = :id")
                    .param("id", d.id()).update();
        } catch (RestClientException e) {
            String status = d.attempts() >= MAX_ATTEMPTS ? "FAILED" : "PENDING";
            jdbc.sql("UPDATE webhook_delivery SET status = :s, last_error = :e WHERE id = :id")
                    .param("s", status).param("e", truncate(e.getMessage())).param("id", d.id()).update();
            log.warn("Webhook {} delivery attempt {} failed: {}", d.eventType(), d.attempts(), e.getMessage());
        }
    }

    private static String truncate(String s) {
        if (s == null) {
            return "error";
        }
        return s.length() > 500 ? s.substring(0, 500) : s;
    }
}
