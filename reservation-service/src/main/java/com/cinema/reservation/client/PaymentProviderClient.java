package com.cinema.reservation.client;

import com.cinema.reservation.client.ProviderModels.AuthorizeRequest;
import com.cinema.reservation.client.ProviderModels.ProviderPayment;
import com.cinema.reservation.client.ProviderResult.Lookup;
import com.cinema.reservation.config.PaymentProviderProperties;
import com.cinema.reservation.model.PaymentRow;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * The only way to talk to the payment provider. Every call is:
 *
 * <pre>
 *   Retry( CircuitBreaker( RateLimiter( Bulkhead( HTTP call with per-attempt timeout ) ) ) )  + overall deadline
 * </pre>
 *
 * <ul>
 *   <li><b>Retry is outermost</b>: each attempt is individually seen (and counted) by the breaker, and a retry is
 *       refused fast once the breaker opens.</li>
 *   <li><b>Bulkhead is innermost</b>: it bounds concurrent in-flight HTTP calls, not callers waiting on backoff.</li>
 *   <li>The breaker ignores declines and other 4xx: business outcomes must not open it. It also ignores
 *       rate-limiter and bulkhead rejections, which are our own back-pressure and not provider health.</li>
 *   <li>Retries are safe only because every operation carries a stable {@code Idempotency-Key}.</li>
 * </ul>
 *
 * The client never opens or joins a database transaction.
 */
@Component
public class PaymentProviderClient {

    private static final Logger log = LoggerFactory.getLogger(PaymentProviderClient.class);
    public static final String RESILIENCE_NAME = "paymentProvider";

    private final RestClient restClient;
    private final ProviderErrorClassifier classifier;
    private final PaymentProviderProperties props;
    private final Clock clock;
    private final CircuitBreaker circuitBreaker;
    private final Retry retry;
    private final Retry lookupRetry;
    private final Bulkhead bulkhead;
    private final RateLimiter rateLimiter;
    private final MeterRegistry meters;

    public PaymentProviderClient(RestClient paymentProviderRestClient, ProviderErrorClassifier classifier,
                                 PaymentProviderProperties props, Clock clock, CircuitBreakerRegistry breakers,
                                 RetryRegistry retries, BulkheadRegistry bulkheads, RateLimiterRegistry rateLimiters,
                                 MeterRegistry meters) {
        this.restClient = paymentProviderRestClient;
        this.classifier = classifier;
        this.props = props;
        this.clock = clock;
        this.circuitBreaker = breakers.circuitBreaker(RESILIENCE_NAME);
        this.retry = retries.retry(RESILIENCE_NAME);
        this.lookupRetry = retries.retry("paymentProviderLookup");
        this.bulkhead = bulkheads.bulkhead(RESILIENCE_NAME);
        this.rateLimiter = rateLimiters.rateLimiter(RESILIENCE_NAME);
        this.meters = meters;
    }

    public boolean isCircuitOpen() {
        return circuitBreaker.getState() == CircuitBreaker.State.OPEN
                || circuitBreaker.getState() == CircuitBreaker.State.FORCED_OPEN;
    }

    public ProviderResult authorize(PaymentRow payment, String paymentToken) {
        String key = payment.idempotencyKey("auth");
        AuthorizeRequest body = new AuthorizeRequest(payment.reservationId().toString(), payment.amountMinor(),
                payment.currency(), paymentToken);
        return execute("AUTHORIZE", () -> restClient.post().uri("/v1/payments/authorizations")
                .header("Idempotency-Key", key).body(body).retrieve().body(ProviderPayment.class));
    }

    public ProviderResult capture(PaymentRow payment) {
        String key = payment.idempotencyKey("capture");
        return execute("CAPTURE", () -> restClient.post().uri("/v1/payments/{id}/capture", payment.providerPaymentId())
                .header("Idempotency-Key", key).retrieve().body(ProviderPayment.class));
    }

    public ProviderResult cancel(PaymentRow payment) {
        String key = payment.idempotencyKey("void");
        return execute("CANCEL", () -> restClient.post().uri("/v1/payments/{id}/cancel", payment.providerPaymentId())
                .header("Idempotency-Key", key).retrieve().body(ProviderPayment.class));
    }

    public ProviderResult refund(PaymentRow payment) {
        String key = payment.idempotencyKey("refund");
        return execute("REFUND", () -> restClient.post().uri("/v1/payments/{id}/refunds", payment.providerPaymentId())
                .header("Idempotency-Key", key).retrieve().body(ProviderPayment.class));
    }

    /**
     * Status lookup by merchant reference (our reservation id). This is how we learn the truth after an
     * ambiguous outcome, even when we never received the provider's payment id (lost response).
     */
    public Lookup lookup(String merchantReference) {
        Supplier<ProviderPayment> call = () -> {
            try {
                return restClient.get().uri("/v1/payments?merchantReference={ref}", merchantReference)
                        .retrieve().body(ProviderPayment.class);
            } catch (HttpClientErrorException.NotFound e) {
                return null;
            } catch (RestClientException e) {
                throw classifier.classify(e);
            }
        };
        Supplier<ProviderPayment> decorated = Retry.decorateSupplier(lookupRetry,
                CircuitBreaker.decorateSupplier(circuitBreaker, Bulkhead.decorateSupplier(bulkhead, call)));
        try {
            ProviderPayment payment = decorated.get();
            count("STATUS", payment == null ? "not_found" : "success");
            return payment == null ? new Lookup.NotFound() : new Lookup.Found(payment);
        } catch (RuntimeException e) {
            count("STATUS", "failed");
            return new Lookup.Failed(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private ProviderResult execute(String operation, Supplier<ProviderPayment> httpCall) {
        Instant deadline = clock.instant().plus(props.operationDeadline());
        AttemptTracker tracker = new AttemptTracker();

        Supplier<ProviderPayment> attempt = () -> {
            if (clock.instant().isAfter(deadline)) {
                throw new ProviderCallException.DeadlineExceeded();
            }
            tracker.attempts++;
            try {
                return httpCall.get();
            } catch (RestClientException e) {
                ProviderCallException classified = classifier.classify(e);
                if (classified instanceof ProviderCallException.Transient t && t.possiblyProcessed()) {
                    tracker.possiblyProcessed = true;
                }
                throw classified;
            }
        };

        // Innermost first: Bulkhead -> RateLimiter -> CircuitBreaker -> Retry (outermost).
        Supplier<ProviderPayment> decorated = Bulkhead.decorateSupplier(bulkhead, attempt);
        decorated = RateLimiter.decorateSupplier(rateLimiter, decorated);
        decorated = CircuitBreaker.decorateSupplier(circuitBreaker, decorated);
        decorated = Retry.decorateSupplier(retry, decorated);

        ProviderResult result;
        try {
            result = new ProviderResult.Success(decorated.get());
        } catch (ProviderCallException.Declined e) {
            result = new ProviderResult.Declined(e.code());
        } catch (ProviderCallException.Rejected e) {
            result = new ProviderResult.Rejected(e.httpStatus(), e.code());
        } catch (CallNotPermittedException | BulkheadFullException | RequestNotPermitted e) {
            // Rejected locally. Only uncertain if an *earlier* attempt may have reached the provider.
            result = tracker.possiblyProcessed
                    ? new ProviderResult.Unknown("earlier attempt uncertain, then " + e.getClass().getSimpleName())
                    : new ProviderResult.NotAttempted(e.getClass().getSimpleName());
        } catch (ProviderCallException e) {
            result = tracker.possiblyProcessed
                    ? new ProviderResult.Unknown(e.getMessage())
                    : new ProviderResult.NotAttempted(e.getMessage());
        }
        count(operation, outcomeTag(result));
        if (tracker.attempts > 1) {
            log.info("Provider {} finished after {} attempts: {}", operation, tracker.attempts, outcomeTag(result));
        }
        return result;
    }

    private static String outcomeTag(ProviderResult result) {
        return switch (result) {
            case ProviderResult.Success s -> "success";
            case ProviderResult.Declined d -> "declined";
            case ProviderResult.Rejected r -> "rejected";
            case ProviderResult.NotAttempted n -> "not_attempted";
            case ProviderResult.Unknown u -> "unknown";
        };
    }

    private void count(String operation, String outcome) {
        meters.counter("booking.payment.provider.calls", "operation", operation, "outcome", outcome).increment();
    }

    /** Mutable per-invocation state shared by all retry attempts of one operation. */
    private static final class AttemptTracker {
        private int attempts;
        private boolean possiblyProcessed;
    }
}
