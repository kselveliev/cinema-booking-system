package com.cinema.notification.client;

import com.cinema.notification.config.NotificationProperties;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Stand-in for an email provider (SES, SendGrid, ...). Logs instead of sending; can be told to fail. */
@Component
public class MockEmailSender {

    private static final Logger log = LoggerFactory.getLogger(MockEmailSender.class);

    private final AtomicReference<Double> failureRate;

    public MockEmailSender(NotificationProperties props) {
        this.failureRate = new AtomicReference<>(props.emailFailureRate());
    }

    public void send(String to, String subject, String body) {
        if (ThreadLocalRandom.current().nextDouble() < failureRate.get()) {
            throw new EmailDeliveryException("Simulated email provider failure");
        }
        log.info("EMAIL to={} subject=\"{}\" ({} chars)", mask(to), subject, body.length());
    }

    public void setFailureRate(double rate) {
        failureRate.set(Math.max(0, Math.min(1, rate)));
    }

    public double failureRate() {
        return failureRate.get();
    }

    /** No full email addresses in logs: u***@example.com. */
    static String mask(String email) {
        int at = email.indexOf('@');
        if (at <= 0) {
            return "***";
        }
        return email.charAt(0) + "***" + email.substring(at);
    }

    public static class EmailDeliveryException extends RuntimeException {
        public EmailDeliveryException(String message) {
            super(message);
        }
    }
}
