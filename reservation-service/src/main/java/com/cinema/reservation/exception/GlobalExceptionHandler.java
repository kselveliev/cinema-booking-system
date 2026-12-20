package com.cinema.reservation.exception;

import com.cinema.reservation.exception.BookingExceptions.IdempotencyKeyReuseException;
import com.cinema.reservation.exception.BookingExceptions.InvalidReservationException;
import com.cinema.reservation.exception.BookingExceptions.PaymentProviderUnavailableException;
import com.cinema.reservation.exception.BookingExceptions.ReservationNotFoundException;
import com.cinema.reservation.exception.BookingExceptions.ReservationStateConflictException;
import com.cinema.reservation.exception.BookingExceptions.SeatContendedException;
import com.cinema.reservation.exception.BookingExceptions.SeatUnavailableException;
import jakarta.validation.ConstraintViolationException;
import java.net.URI;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** RFC 9457 Problem Details with stable {@code type} URIs that clients can branch on. */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private static final String TYPE_BASE = "https://cinema.example.com/problems/";

    @ExceptionHandler(SeatUnavailableException.class)
    ProblemDetail seatUnavailable(SeatUnavailableException e) {
        ProblemDetail pd = problem(HttpStatus.CONFLICT, "seat-unavailable", "Seat unavailable", e.getMessage());
        pd.setProperty("seatId", e.seatId());
        return pd;
    }

    @ExceptionHandler(SeatContendedException.class)
    ProblemDetail seatContended(SeatContendedException e) {
        return problem(HttpStatus.CONFLICT, "seat-contended", "Seat contended", e.getMessage());
    }

    @ExceptionHandler(IdempotencyKeyReuseException.class)
    ProblemDetail idempotencyReuse(IdempotencyKeyReuseException e) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency-key-reuse", "Idempotency key reused", e.getMessage());
    }

    @ExceptionHandler(InvalidReservationException.class)
    ProblemDetail invalid(InvalidReservationException e) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-reservation", "Invalid reservation", e.getMessage());
    }

    @ExceptionHandler(ReservationNotFoundException.class)
    ProblemDetail notFound(ReservationNotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "not-found", "Not found", e.getMessage());
    }

    @ExceptionHandler(ReservationStateConflictException.class)
    ProblemDetail conflict(ReservationStateConflictException e) {
        return problem(HttpStatus.CONFLICT, "invalid-state", "Operation not allowed in current state", e.getMessage());
    }

    @ExceptionHandler(PaymentProviderUnavailableException.class)
    ResponseEntity<ProblemDetail> paymentsUnavailable(PaymentProviderUnavailableException e) {
        ProblemDetail pd = problem(HttpStatus.SERVICE_UNAVAILABLE, "payments-unavailable", "Payments unavailable",
                e.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "15").body(pd);
    }

    /**
     * Connection pool exhausted (or the hold transaction timed out): the service is saturated. Shed load with a
     * retryable 503 instead of a 500. The request had no effect: its transaction never started or was rolled back.
     */
    @ExceptionHandler({DataAccessResourceFailureException.class, CannotCreateTransactionException.class,
            TransactionTimedOutException.class, QueryTimeoutException.class})
    ResponseEntity<ProblemDetail> overloaded(Exception e) {
        log.warn("Shedding load: {}", e.getMessage());
        ProblemDetail pd = problem(HttpStatus.SERVICE_UNAVAILABLE, "overloaded", "Service overloaded",
                "The booking service is saturated; retry shortly with the same Idempotency-Key");
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "1").body(pd);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    ProblemDetail constraint(ConstraintViolationException e) {
        return problem(HttpStatus.BAD_REQUEST, "validation-error", "Invalid request", e.getMessage());
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException ex,
            HttpHeaders headers, org.springframework.http.HttpStatusCode status,
            org.springframework.web.context.request.WebRequest request) {
        return ResponseEntity.badRequest().body(problem(HttpStatus.BAD_REQUEST, "validation-error", "Invalid request",
                "Request parameter or header failed validation"));
    }

    @Override
    protected ResponseEntity<Object> handleServletRequestBindingException(
            org.springframework.web.bind.ServletRequestBindingException ex, HttpHeaders headers,
            org.springframework.http.HttpStatusCode status, org.springframework.web.context.request.WebRequest request) {
        String detail = ex instanceof MissingRequestHeaderException missing
                ? "Missing required header: " + missing.getHeaderName() : ex.getMessage();
        return ResponseEntity.badRequest().body(problem(HttpStatus.BAD_REQUEST, "validation-error", "Invalid request", detail));
    }

    static ProblemDetail problem(HttpStatus status, String type, String title, String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setType(URI.create(TYPE_BASE + type));
        pd.setTitle(title);
        return pd;
    }
}
