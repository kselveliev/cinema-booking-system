-- payment_db, owned by the mock payment provider ("the PSP"). Independent of reservation_db by design:
-- the provider is the source of truth for money movement; the reservation service only learns about it via API/webhooks.

CREATE TABLE provider_payment (
    id                 VARCHAR(40)  PRIMARY KEY,           -- pay_xxx
    merchant_reference VARCHAR(100) NOT NULL UNIQUE,        -- one payment per merchant order: duplicate-charge guard
    amount_minor       BIGINT       NOT NULL CHECK (amount_minor > 0),
    currency           VARCHAR(3)   NOT NULL,
    status             VARCHAR(16)  NOT NULL CHECK (status IN ('PENDING', 'AUTHORIZED', 'CAPTURED', 'DECLINED', 'CANCELLED', 'REFUNDED')),
    decline_code       VARCHAR(40),
    confirm_at         TIMESTAMPTZ,                         -- delayed-confirmation mode
    version            BIGINT       NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX ix_provider_payment_pending ON provider_payment (confirm_at) WHERE status = 'PENDING';

-- Stored responses keyed by Idempotency-Key: a retried request gets the original response, never a second charge.
CREATE TABLE provider_idempotency (
    idempotency_key VARCHAR(200) PRIMARY KEY,
    operation       VARCHAR(16)  NOT NULL,
    request_hash    VARCHAR(64)  NOT NULL,
    response_status INT,
    response_body   TEXT,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- Provider-side outbox for webhooks (at-least-once delivery, retries with backoff).
CREATE TABLE webhook_delivery (
    id              UUID PRIMARY KEY,
    event_id        VARCHAR(64)  NOT NULL,   -- not unique: duplicate-delivery mode intentionally sends copies
    event_type      VARCHAR(40)  NOT NULL,
    payment_id      VARCHAR(40)  NOT NULL REFERENCES provider_payment (id),
    payload         TEXT         NOT NULL,
    status          VARCHAR(16)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DELIVERED', 'FAILED')),
    attempts        INT          NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_error      VARCHAR(500),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    delivered_at    TIMESTAMPTZ
);
CREATE INDEX ix_webhook_pending ON webhook_delivery (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX ix_webhook_event ON webhook_delivery (event_id);
