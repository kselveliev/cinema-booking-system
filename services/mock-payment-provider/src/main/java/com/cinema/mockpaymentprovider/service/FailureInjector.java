package com.cinema.mockpaymentprovider.service;

import com.cinema.mockpaymentprovider.dto.ApiModels.ApiResult;
import com.cinema.mockpaymentprovider.dto.ApiModels.ErrorResponse;
import com.cinema.mockpaymentprovider.model.FailureMode;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Applies the active {@link FailureMode} around provider operations. The default is {@link FailureMode#NONE},
 * and it can only be changed through {@code AdminController}, which exists only in the dev-failure-injection profile.
 */
@Component
public class FailureInjector {

    private static final Logger log = LoggerFactory.getLogger(FailureInjector.class);

    public enum Operation { AUTHORIZE, CAPTURE, CANCEL, REFUND, STATUS }

    /**
     * @param operations operations affected (empty = all)
     */
    public record FailureConfig(FailureMode mode, long delayMs, double probability, Set<Operation> operations) {
        public static FailureConfig none() {
            return new FailureConfig(FailureMode.NONE, 0, 0, EnumSet.noneOf(Operation.class));
        }

        boolean applies(Operation op) {
            return operations == null || operations.isEmpty() || operations.contains(op);
        }
    }

    private final AtomicReference<FailureConfig> config = new AtomicReference<>(FailureConfig.none());

    public FailureConfig current() {
        return config.get();
    }

    public void set(FailureConfig newConfig) {
        log.warn("FAILURE MODE CHANGED: {}", newConfig);
        config.set(newConfig);
    }

    public void reset() {
        set(FailureConfig.none());
    }

    public boolean isActive(FailureMode mode, Operation op) {
        FailureConfig c = config.get();
        return c.mode() == mode && c.applies(op);
    }

    public long delayMs() {
        return config.get().delayMs();
    }

    /** Wraps a provider operation with the configured pre- and post-processing failures. */
    public ApiResult around(Operation op, Supplier<ApiResult> operation) {
        FailureConfig c = config.get();
        if (!c.applies(op)) {
            return operation.get();
        }
        switch (c.mode()) {
            case HTTP_500 -> {
                return error(500, "internal_error");
            }
            case HTTP_503 -> {
                return error(503, "service_unavailable");
            }
            case HTTP_429 -> {
                return error(429, "rate_limited");
            }
            case OUTAGE -> {
                return error(503, "outage");
            }
            case RANDOM_TRANSIENT -> {
                if (ThreadLocalRandom.current().nextDouble() < c.probability()) {
                    return error(503, "transient");
                }
            }
            case SLOW -> sleep(c.delayMs() > 0 ? c.delayMs() : 2_000);
            case TIMEOUT -> sleep(c.delayMs() > 0 ? c.delayMs() : 30_000);
            case REFUND_FAILURE -> {
                if (op == Operation.REFUND) {
                    return error(500, "refund_failed");
                }
            }
            default -> { }
        }
        ApiResult result = operation.get(); // committed
        if (c.mode() == FailureMode.LOST_RESPONSE && op != Operation.STATUS) {
            // The payment HAS been processed and committed; the client will never see this response.
            sleep(c.delayMs() > 0 ? c.delayMs() : 5_000);
            return error(504, "gateway_timeout");
        }
        return result;
    }

    private static ApiResult error(int status, String code) {
        return new ApiResult(status, new ErrorResponse(code, "Simulated provider failure: " + code));
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
