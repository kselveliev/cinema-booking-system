package com.cinema.reservation.payment;

import com.cinema.reservation.payment.ProviderModels.ProviderError;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Maps raw HTTP client failures to retry and certainty semantics. This is the heart of "don't treat a timeout
 * as failure":
 *
 * <table>
 *   <caption>Classification</caption>
 *   <tr><th>Failure</th><th>Retry?</th><th>Could the provider have processed it?</th></tr>
 *   <tr><td>connection refused / connect timeout / DNS</td><td>yes</td><td>no</td></tr>
 *   <tr><td>read timeout / connection reset</td><td>yes (idempotency key)</td><td><b>yes</b></td></tr>
 *   <tr><td>429</td><td>yes</td><td>no</td></tr>
 *   <tr><td>5xx</td><td>yes (idempotency key)</td><td><b>yes</b> (conservative)</td></tr>
 *   <tr><td>409 request_in_progress</td><td>yes</td><td>yes</td></tr>
 *   <tr><td>402 decline</td><td>no</td><td>final</td></tr>
 *   <tr><td>other 4xx</td><td>no</td><td>final (our bug or invalid state)</td></tr>
 * </table>
 */
@Component
public class ProviderErrorClassifier {

    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public ProviderCallException classify(RestClientException e) {
        if (e instanceof RestClientResponseException response) {
            return classifyStatus(response.getStatusCode(), errorCode(response));
        }
        if (e instanceof ResourceAccessException) {
            Throwable cause = rootCause(e);
            boolean notSent = cause instanceof ConnectException
                    || cause instanceof HttpConnectTimeoutException
                    || cause instanceof UnknownHostException
                    || cause instanceof NoRouteToHostException;
            return new ProviderCallException.Transient("I/O error: " + cause.getClass().getSimpleName(), null, !notSent, e);
        }
        // Unknown client-side failure after the request may have been written: assume it may have been processed.
        return new ProviderCallException.Transient("Unexpected client error: " + e.getClass().getSimpleName(), null, true, e);
    }

    ProviderCallException classifyStatus(HttpStatusCode status, String code) {
        int value = status.value();
        if (value == 402) {
            return new ProviderCallException.Declined(code == null ? "declined" : code);
        }
        if (value == 429) {
            return new ProviderCallException.Transient("Rate limited by provider", value, false, null);
        }
        if (value == 409 && "request_in_progress".equals(code)) {
            return new ProviderCallException.Transient("Same idempotency key still in progress", value, true, null);
        }
        if (status.is5xxServerError()) {
            return new ProviderCallException.Transient("Provider error " + value, value, true, null);
        }
        return new ProviderCallException.Rejected(value, code == null ? "rejected" : code);
    }

    private static String errorCode(RestClientResponseException e) {
        String body = e.getResponseBodyAsString();
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            ProviderError error = JSON.readValue(body, ProviderError.class);
            return error == null ? null : error.error();
        } catch (JsonProcessingException ignored) {
            return null; // non-JSON error page (e.g. from a proxy)
        }
    }

    private static Throwable rootCause(Throwable t) {
        Throwable current = t;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }
}
