package com.cinema.moviesearch.exception;

/** Thrown when we shed load (e.g. Redis down and the DB fallback bulkhead is full). Mapped to HTTP 503. */
public class ServiceOverloadedException extends RuntimeException {
    public ServiceOverloadedException(String message, Throwable cause) {
        super(message, cause);
    }
}
