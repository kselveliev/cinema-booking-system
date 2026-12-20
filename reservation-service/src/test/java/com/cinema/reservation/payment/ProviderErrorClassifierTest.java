package com.cinema.reservation.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

class ProviderErrorClassifierTest {

    private final ProviderErrorClassifier classifier = new ProviderErrorClassifier();

    @Test
    void connectionRefusedIsRetryableAndCertainlyNotProcessed() {
        var e = classifier.classify(new ResourceAccessException("refused", new ConnectException("refused")));
        assertThat(e).isInstanceOf(ProviderCallException.Transient.class);
        assertThat(((ProviderCallException.Transient) e).possiblyProcessed()).isFalse();
    }

    @Test
    void connectTimeoutIsNotProcessedButReadTimeoutMightBe() {
        var connect = (ProviderCallException.Transient) classifier.classify(
                new ResourceAccessException("x", new HttpConnectTimeoutException("connect timed out")));
        var read = (ProviderCallException.Transient) classifier.classify(
                new ResourceAccessException("x", new HttpTimeoutException("request timed out")));
        assertThat(connect.possiblyProcessed()).isFalse();
        assertThat(read.possiblyProcessed()).as("a read timeout must never be treated as 'not charged'").isTrue();
    }

    @Test
    void connectionResetMayHaveBeenProcessed() {
        var e = (ProviderCallException.Transient) classifier.classify(
                new ResourceAccessException("reset", new IOException("Connection reset")));
        assertThat(e.possiblyProcessed()).isTrue();
    }

    @Test
    void serverErrorsAreRetryableAndAmbiguous() {
        var e = classifier.classify(HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "x",
                HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8));
        assertThat(e).isInstanceOf(ProviderCallException.Transient.class);
        assertThat(((ProviderCallException.Transient) e).possiblyProcessed()).isTrue();
    }

    @Test
    void tooManyRequestsIsRetryableAndNotProcessed() {
        var e = classifier.classifyStatus(HttpStatusCode.valueOf(429), null);
        assertThat(((ProviderCallException.Transient) e).possiblyProcessed()).isFalse();
    }

    @Test
    void declineIsPermanentAndNeverRetried() {
        var body = "{\"error\":\"card_declined\",\"message\":\"Declined\"}".getBytes(StandardCharsets.UTF_8);
        var e = classifier.classify(HttpClientErrorException.create(HttpStatus.PAYMENT_REQUIRED, "x", HttpHeaders.EMPTY,
                body, StandardCharsets.UTF_8));
        assertThat(e).isInstanceOf(ProviderCallException.Declined.class);
        assertThat(((ProviderCallException.Declined) e).code()).isEqualTo("card_declined");
    }

    @Test
    void otherClientErrorsArePermanentRejectionsButInProgressConflictIsRetried() {
        assertThat(classifier.classifyStatus(HttpStatusCode.valueOf(409), "invalid_state"))
                .isInstanceOf(ProviderCallException.Rejected.class);
        assertThat(classifier.classifyStatus(HttpStatusCode.valueOf(400), null))
                .isInstanceOf(ProviderCallException.Rejected.class);
        assertThat(classifier.classifyStatus(HttpStatusCode.valueOf(409), "request_in_progress"))
                .isInstanceOf(ProviderCallException.Transient.class);
    }
}
