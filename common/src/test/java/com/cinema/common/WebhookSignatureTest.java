package com.cinema.common;

import static org.assertj.core.api.Assertions.assertThat;

import com.cinema.common.security.WebhookSignature;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class WebhookSignatureTest {

    private static final String SECRET = "whsec_test";
    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");

    @Test
    void validSignatureVerifies() {
        String header = WebhookSignature.sign(SECRET, NOW, "{\"a\":1}");
        assertThat(WebhookSignature.verify(header, "{\"a\":1}", SECRET, NOW, Duration.ofMinutes(5))).isTrue();
    }

    @Test
    void tamperedBodyWrongSecretAndStaleTimestampAreRejected() {
        String header = WebhookSignature.sign(SECRET, NOW, "{\"a\":1}");
        assertThat(WebhookSignature.verify(header, "{\"a\":2}", SECRET, NOW, Duration.ofMinutes(5))).isFalse();
        assertThat(WebhookSignature.verify(header, "{\"a\":1}", "other", NOW, Duration.ofMinutes(5))).isFalse();
        assertThat(WebhookSignature.verify(header, "{\"a\":1}", SECRET, NOW.plus(Duration.ofMinutes(6)), Duration.ofMinutes(5)))
                .isFalse();
        assertThat(WebhookSignature.verify("garbage", "{}", SECRET, NOW, Duration.ofMinutes(5))).isFalse();
        assertThat(WebhookSignature.verify(null, "{}", SECRET, NOW, Duration.ofMinutes(5))).isFalse();
    }
}
