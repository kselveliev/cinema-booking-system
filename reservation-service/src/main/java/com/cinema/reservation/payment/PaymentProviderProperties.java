package com.cinema.reservation.payment;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "payment.provider")
public record PaymentProviderProperties(
        String baseUrl,
        String apiKey,
        String webhookSecret,
        Duration connectTimeout,
        /* per-attempt response timeout */
        Duration readTimeout,
        /* overall deadline across all retry attempts of one operation */
        Duration operationDeadline,
        Duration webhookTolerance) {
}
