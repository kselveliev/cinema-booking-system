package com.cinema.common.web;

/** Correlation ID header and MDC key shared by every service. */
public final class CorrelationId {
    public static final String HEADER = "X-Correlation-Id";
    public static final String MDC_KEY = "correlationId";
    /** Upper bound on accepted inbound IDs, to avoid log injection or log flooding via the header. */
    public static final int MAX_LENGTH = 64;

    private CorrelationId() {
    }

    /** Accept only a conservative charset so untrusted header values can't inject into logs. */
    public static boolean isValid(String value) {
        return value != null && !value.isEmpty() && value.length() <= MAX_LENGTH && value.matches("[A-Za-z0-9._-]+");
    }
}
