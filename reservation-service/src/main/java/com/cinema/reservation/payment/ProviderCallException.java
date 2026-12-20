package com.cinema.reservation.payment;

/**
 * Classified provider failure, thrown inside the resilience decorators so Retry and CircuitBreaker can decide
 * based on the type. Only {@link Transient} is retried and recorded as a breaker failure.
 */
public abstract sealed class ProviderCallException extends RuntimeException {

    private final Integer httpStatus;

    protected ProviderCallException(String message, Integer httpStatus, Throwable cause) {
        super(message, cause, false, false);
        this.httpStatus = httpStatus;
    }

    public Integer httpStatus() {
        return httpStatus;
    }

    /** Retryable. {@code possiblyProcessed} records whether the provider may have executed the request. */
    public static final class Transient extends ProviderCallException {
        private final boolean possiblyProcessed;

        public Transient(String message, Integer httpStatus, boolean possiblyProcessed, Throwable cause) {
            super(message, httpStatus, cause);
            this.possiblyProcessed = possiblyProcessed;
        }

        public boolean possiblyProcessed() {
            return possiblyProcessed;
        }
    }

    public static final class Declined extends ProviderCallException {
        private final String code;

        public Declined(String code) {
            super("Payment declined: " + code, 402, null);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    public static final class Rejected extends ProviderCallException {
        private final String code;

        public Rejected(int status, String code) {
            super("Provider rejected request: " + status + " " + code, status, null);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /** The overall operation deadline passed before another attempt could start. */
    public static final class DeadlineExceeded extends ProviderCallException {
        public DeadlineExceeded() {
            super("Overall provider operation deadline exceeded", null, null);
        }
    }
}
