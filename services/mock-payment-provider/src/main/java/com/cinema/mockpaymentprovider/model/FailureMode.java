package com.cinema.mockpaymentprovider.model;

/** Simulated provider behaviors, switchable at runtime in the dev-failure-injection profile. */
public enum FailureMode {
    /** Normal successful processing. */
    NONE,
    /** Every authorization is declined (402). */
    DECLINE_ALL,
    /** 500 before processing. */
    HTTP_500,
    /** 503 before processing. */
    HTTP_503,
    /** 429 before processing. */
    HTTP_429,
    /** Sleep delayMs, then process normally (slow-call threshold demo). */
    SLOW,
    /** Sleep delayMs (default 30 s), longer than the client timeout, then process late. */
    TIMEOUT,
    /** With the given probability, 503 before processing. */
    RANDOM_TRANSIENT,
    /** Every endpoint, including status lookups, answers 503 (persistent outage). */
    OUTAGE,
    /**
     * Process and commit, then hold the response past the client's timeout and fail it: "charged but response lost".
     * Webhooks for affected payments are delayed by 60 s, so the merchant has to reconcile via status lookup.
     */
    LOST_RESPONSE,
    /** Authorize returns PENDING; the final status arrives later via webhook (and status lookup). */
    DELAYED_CONFIRMATION,
    /** Each webhook is delivered three times. */
    DUPLICATE_WEBHOOKS,
    /** "authorized" webhooks are delayed so they arrive after "captured". */
    OUT_OF_ORDER_WEBHOOKS,
    /** Refunds fail with 500. */
    REFUND_FAILURE
}
