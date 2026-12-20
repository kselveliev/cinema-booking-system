package com.cinema.reservation.payment;

import com.cinema.reservation.payment.ProviderModels.ProviderPayment;

/**
 * Outcome of one logical provider operation, after retries. The distinction that matters is
 * <b>NotAttempted</b> versus <b>Unknown</b>:
 * <ul>
 *   <li>{@link NotAttempted}: we are certain no request reached the provider (breaker open, bulkhead or rate
 *       limiter rejected, connection refused, 429). It is safe to try again later.</li>
 *   <li>{@link Unknown}: a request may have been processed (timeout, connection reset, 5xx). <b>Never</b>
 *       treat this as failure. Resolve it through reconciliation.</li>
 * </ul>
 */
public sealed interface ProviderResult {

    record Success(ProviderPayment payment) implements ProviderResult {
    }

    /** Business decline (e.g. card declined). Final, never retried. */
    record Declined(String code) implements ProviderResult {
    }

    /** Permanent rejection (4xx other than decline), e.g. invalid state for capture. Never retried. */
    record Rejected(int httpStatus, String code) implements ProviderResult {
    }

    record NotAttempted(String reason) implements ProviderResult {
    }

    record Unknown(String reason) implements ProviderResult {
    }

    /** Status lookup result. */
    sealed interface Lookup {
        record Found(ProviderPayment payment) implements Lookup {
        }

        record NotFound() implements Lookup {
        }

        record Failed(String reason) implements Lookup {
        }
    }
}
