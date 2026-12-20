package com.cinema.moviesearch.exception;

/** The reservation service could not be reached and no stale snapshot exists. Mapped to HTTP 503. */
public class DownstreamUnavailableException extends RuntimeException {
    public DownstreamUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
