package com.cinema.notification.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "notification")
public record NotificationProperties(int maxAttempts, Duration baseBackoff, Duration maxBackoff, Duration lease,
                                     int batchSize, double emailFailureRate) {
}
