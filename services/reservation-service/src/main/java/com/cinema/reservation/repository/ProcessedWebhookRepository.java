package com.cinema.reservation.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ProcessedWebhookRepository {

    private final JdbcClient jdbc;

    public ProcessedWebhookRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true the first time an event id is seen; false for duplicates. Runs in the same tx as applying it. */
    public boolean markProcessed(String eventId, String eventType, String providerPaymentId) {
        return jdbc.sql("""
                        INSERT INTO processed_webhook (event_id, event_type, provider_payment_id)
                        VALUES (:id, :type, :pid) ON CONFLICT (event_id) DO NOTHING
                        """)
                .param("id", eventId).param("type", eventType).param("pid", providerPaymentId)
                .update() == 1;
    }
}
