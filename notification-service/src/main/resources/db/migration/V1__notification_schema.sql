-- notification_db, owned by notification-service.

-- Idempotent consumer: an event id is recorded once; redeliveries (at-least-once outbox) are no-ops.
CREATE TABLE processed_event (
    event_id    UUID PRIMARY KEY,
    event_type  VARCHAR(64) NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE notification (
    id              UUID PRIMARY KEY,
    event_id        UUID         NOT NULL UNIQUE REFERENCES processed_event (event_id),
    reservation_id  UUID         NOT NULL,
    event_type      VARCHAR(64)  NOT NULL,
    recipient       VARCHAR(320) NOT NULL,
    subject         VARCHAR(200) NOT NULL,
    body            TEXT         NOT NULL,
    status          VARCHAR(16)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SENT', 'FAILED')),
    attempts        INT          NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_error      VARCHAR(500),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    sent_at         TIMESTAMPTZ
);
CREATE INDEX ix_notification_due ON notification (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX ix_notification_reservation ON notification (reservation_id);
