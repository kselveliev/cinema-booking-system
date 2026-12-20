package com.cinema.reservation.exception;

/** A transition not permitted by the state machine was requested. This indicates a programming error. */
public class InvalidStateTransitionException extends RuntimeException {
    public InvalidStateTransitionException(String entity, Object from, Object to) {
        super("Invalid " + entity + " transition " + from + " -> " + to);
    }
}
