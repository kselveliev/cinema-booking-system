-- reservation_db, owned exclusively by reservation-service.
-- PostgreSQL is the authoritative source of truth for seat availability.

CREATE TABLE app_user (
    id           UUID PRIMARY KEY,
    email        VARCHAR(320) NOT NULL UNIQUE,
    display_name VARCHAR(100) NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- Read-only projection of catalog screenings needed for booking (provisioned from the catalog; seeded here).
-- In production this would be populated by a ScreeningScheduled event from the catalog service.
CREATE TABLE screening (
    id          UUID PRIMARY KEY,
    movie_title VARCHAR(200) NOT NULL,
    cinema_name VARCHAR(200) NOT NULL,
    hall_name   VARCHAR(50)  NOT NULL,
    starts_at   TIMESTAMPTZ  NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE reservation (
    id             UUID PRIMARY KEY,
    user_id        UUID         NOT NULL REFERENCES app_user (id),
    screening_id   UUID         NOT NULL REFERENCES screening (id),
    status         VARCHAR(32)  NOT NULL CHECK (status IN (
                        'PENDING', 'SEATS_HELD', 'PAYMENT_PENDING', 'PAYMENT_UNKNOWN', 'PAYMENT_AUTHORIZED',
                        'PAYMENT_CAPTURED', 'COMPLETED', 'FAILED', 'EXPIRED', 'CANCELLED',
                        'REFUND_PENDING', 'REFUNDED')),
    total_minor    BIGINT       NOT NULL DEFAULT 0 CHECK (total_minor >= 0),
    currency       VARCHAR(3)      NOT NULL,
    payment_token  VARCHAR(64)  NOT NULL,  -- opaque PSP test token (e.g. tok_visa); never card data
    held_until     TIMESTAMPTZ  NOT NULL,
    failure_reason VARCHAR(255),
    next_action_at TIMESTAMPTZ,            -- when the recovery job should next look at this saga
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    completed_at   TIMESTAMPTZ,
    version        BIGINT       NOT NULL DEFAULT 0
);
CREATE INDEX ix_reservation_user ON reservation (user_id, created_at DESC);
-- Expiry job: active holds ordered by deadline.
CREATE INDEX ix_reservation_active_hold ON reservation (held_until)
    WHERE status IN ('SEATS_HELD', 'PAYMENT_PENDING', 'PAYMENT_UNKNOWN', 'PAYMENT_AUTHORIZED');
-- Saga recovery: non-terminal reservations due for attention.
CREATE INDEX ix_reservation_recovery ON reservation (next_action_at)
    WHERE status IN ('SEATS_HELD', 'PAYMENT_PENDING', 'PAYMENT_AUTHORIZED', 'PAYMENT_CAPTURED');

-- Authoritative seat inventory. One row per (screening, seat). The PK guarantees a seat exists once
-- per screening; reservation_id identifies the single owner of a HELD/BOOKED seat.
CREATE TABLE screening_seat (
    screening_id   UUID        NOT NULL REFERENCES screening (id),
    seat_id        UUID        NOT NULL,
    seat_label     VARCHAR(8)  NOT NULL,
    price_minor    BIGINT      NOT NULL CHECK (price_minor >= 0),
    currency       VARCHAR(3)     NOT NULL,
    status         VARCHAR(16) NOT NULL DEFAULT 'FREE' CHECK (status IN ('FREE', 'HELD', 'BOOKED')),
    reservation_id UUID REFERENCES reservation (id),
    held_until     TIMESTAMPTZ,
    version        BIGINT      NOT NULL DEFAULT 0,
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (screening_id, seat_id),
    -- State invariant enforced by the database itself, not only by application code.
    CONSTRAINT ck_screening_seat_owner CHECK (
        (status = 'FREE'   AND reservation_id IS NULL     AND held_until IS NULL) OR
        (status = 'HELD'   AND reservation_id IS NOT NULL AND held_until IS NOT NULL) OR
        (status = 'BOOKED' AND reservation_id IS NOT NULL))
);
CREATE INDEX ix_screening_seat_reservation ON screening_seat (reservation_id) WHERE reservation_id IS NOT NULL;

CREATE TABLE reservation_seat (
    reservation_id UUID       NOT NULL REFERENCES reservation (id),
    screening_id   UUID       NOT NULL,
    seat_id        UUID       NOT NULL,
    seat_label     VARCHAR(8) NOT NULL,
    price_minor    BIGINT     NOT NULL,
    confirmed      BOOLEAN    NOT NULL DEFAULT FALSE,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (reservation_id, seat_id),
    FOREIGN KEY (screening_id, seat_id) REFERENCES screening_seat (screening_id, seat_id)
);
-- Second, independent line of defense: at most one CONFIRMED reservation per (screening, seat).
CREATE UNIQUE INDEX ux_reservation_seat_confirmed ON reservation_seat (screening_id, seat_id) WHERE confirmed;

-- Audit trail of every state transition: makes sagas debuggable and recoverable.
CREATE TABLE reservation_transition (
    id             BIGSERIAL PRIMARY KEY,
    reservation_id UUID        NOT NULL REFERENCES reservation (id),
    from_status    VARCHAR(32),
    to_status      VARCHAR(32) NOT NULL,
    reason         VARCHAR(255),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_reservation_transition_reservation ON reservation_transition (reservation_id, id);

CREATE TABLE payment (
    id                  UUID PRIMARY KEY,
    reservation_id      UUID        NOT NULL UNIQUE REFERENCES reservation (id),  -- one payment per reservation
    status              VARCHAR(32) NOT NULL CHECK (status IN (
                             'NEW', 'AUTH_PENDING', 'AUTHORIZED', 'CAPTURE_PENDING', 'CAPTURED', 'UNKNOWN',
                             'DECLINED', 'ABANDONED', 'VOID_PENDING', 'VOIDED', 'REFUND_PENDING', 'REFUNDED')),
    provider_payment_id VARCHAR(64) UNIQUE,
    amount_minor        BIGINT      NOT NULL CHECK (amount_minor >= 0),
    currency            VARCHAR(3)     NOT NULL,
    last_error          VARCHAR(512),
    reconcile_attempts  INT         NOT NULL DEFAULT 0,
    next_reconcile_at   TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    version             BIGINT      NOT NULL DEFAULT 0
);
-- Reconciliation queue: uncertain outcomes and pending compensations.
CREATE INDEX ix_payment_reconcile ON payment (next_reconcile_at)
    WHERE status IN ('UNKNOWN', 'VOID_PENDING', 'REFUND_PENDING');

-- Every call made to the provider, for audit and debugging (who called what, with which key, what happened).
CREATE TABLE payment_attempt (
    id              UUID PRIMARY KEY,
    payment_id      UUID        NOT NULL REFERENCES payment (id),
    operation       VARCHAR(16) NOT NULL CHECK (operation IN ('AUTHORIZE', 'CAPTURE', 'CANCEL', 'REFUND', 'STATUS')),
    idempotency_key VARCHAR(128),
    outcome         VARCHAR(24) NOT NULL,
    http_status     INT,
    error_code      VARCHAR(64),
    duration_ms     INT         NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_payment_attempt_payment ON payment_attempt (payment_id, created_at);

-- Client idempotency (Idempotency-Key header). Scoped per user. request_hash detects key reuse with a different body.
-- The FK is deferred because the record is inserted first (to serialize concurrent duplicates early).
CREATE TABLE idempotency_record (
    user_id         UUID         NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash    VARCHAR(64)     NOT NULL,
    reservation_id  UUID         NOT NULL REFERENCES reservation (id) DEFERRABLE INITIALLY DEFERRED,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at      TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (user_id, idempotency_key)
);
CREATE INDEX ix_idempotency_expires ON idempotency_record (expires_at);

-- Transactional outbox: written in the same transaction as the state change it describes.
CREATE TABLE outbox_event (
    id              UUID PRIMARY KEY,
    aggregate_id    UUID          NOT NULL,
    event_type      VARCHAR(64)   NOT NULL,
    payload         JSONB         NOT NULL,
    status          VARCHAR(16)   NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DELIVERED', 'DEAD')),
    attempts        INT           NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ   NOT NULL DEFAULT now(),
    claimed_by      VARCHAR(100),
    lease_until     TIMESTAMPTZ,
    last_error      VARCHAR(1000),
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
    delivered_at    TIMESTAMPTZ
);
CREATE INDEX ix_outbox_pending ON outbox_event (next_attempt_at) WHERE status = 'PENDING';

-- Webhook deduplication (provider delivers at least once).
CREATE TABLE processed_webhook (
    event_id            VARCHAR(100) PRIMARY KEY,
    event_type          VARCHAR(64)  NOT NULL,
    provider_payment_id VARCHAR(64),
    received_at         TIMESTAMPTZ  NOT NULL DEFAULT now()
);
