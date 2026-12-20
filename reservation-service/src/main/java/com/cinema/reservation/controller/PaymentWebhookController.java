package com.cinema.reservation.controller;

import com.cinema.common.security.WebhookSignature;
import com.cinema.reservation.client.ProviderModels.ProviderPayment;
import com.cinema.reservation.config.PaymentProviderProperties;
import com.cinema.reservation.repository.ProcessedWebhookRepository;
import com.cinema.reservation.service.BookingSaga;
import com.cinema.reservation.service.PaymentOutcomeApplier;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Provider webhooks (delivered at least once, possibly out of order).
 * <ol>
 *   <li>Authenticate: HMAC-SHA256 over {@code timestamp.body} with a replay window.</li>
 *   <li>Deduplicate and apply <b>in one transaction</b>: a duplicate event id is a no-op.</li>
 *   <li>Ordering: applyProviderState ignores facts that would move a payment backwards, e.g. AUTHORIZED
 *       arriving after CAPTURED.</li>
 *   <li>Respond 2xx quickly, then continue the saga asynchronously.</li>
 * </ol>
 */
@RestController
@Tag(name = "Payment webhooks")
public class PaymentWebhookController {

    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookController.class);

    public record WebhookEvent(String eventId, String eventType, ProviderPayment payment) {
    }

    private final ObjectMapper objectMapper;
    private final ProcessedWebhookRepository processed;
    private final PaymentOutcomeApplier applier;
    private final BookingSaga saga;
    private final PaymentProviderProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;

    public PaymentWebhookController(ObjectMapper objectMapper, ProcessedWebhookRepository processed,
                                    PaymentOutcomeApplier applier, BookingSaga saga, PaymentProviderProperties props,
                                    TransactionTemplate tx, Clock clock, MeterRegistry meters) {
        this.objectMapper = objectMapper;
        this.processed = processed;
        this.applier = applier;
        this.saga = saga;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
        this.meters = meters;
    }

    @PostMapping("/api/v1/payments/webhooks")
    @Operation(summary = "Payment provider webhook (HMAC-signed, idempotent)")
    public ResponseEntity<?> receive(@RequestHeader(value = WebhookSignature.HEADER, required = false) String signature,
                                     @RequestBody String body) {
        if (!WebhookSignature.verify(signature, body, props.webhookSecret(), clock.instant(), props.webhookTolerance())) {
            meters.counter("booking.webhooks", "result", "invalid_signature").increment();
            ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, "Invalid webhook signature");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(pd);
        }
        WebhookEvent event;
        UUID reservationId;
        try {
            event = objectMapper.readValue(body, WebhookEvent.class);
            reservationId = UUID.fromString(event.payment().merchantReference());
        } catch (JsonProcessingException | RuntimeException e) {
            meters.counter("booking.webhooks", "result", "malformed").increment();
            return ResponseEntity.badRequest().body(ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Malformed event"));
        }

        Boolean firstDelivery = tx.execute(s -> {
            if (!processed.markProcessed(event.eventId(), event.eventType(), event.payment().paymentId())) {
                return false;
            }
            applier.applyProviderState(reservationId, event.payment(), "webhook " + event.eventType());
            return true;
        });
        if (Boolean.TRUE.equals(firstDelivery)) {
            meters.counter("booking.webhooks", "result", "applied").increment();
            saga.advanceAsync(reservationId);
            return ResponseEntity.ok(Map.of("status", "processed"));
        }
        meters.counter("booking.webhooks", "result", "duplicate").increment();
        log.info("Duplicate webhook {} ignored", event.eventId());
        return ResponseEntity.ok(Map.of("status", "duplicate"));
    }
}
