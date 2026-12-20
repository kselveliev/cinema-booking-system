# Database Design

PostgreSQL 16. There are four databases, one per service, each with its own login role. `PUBLIC` is revoked on every
database, so the services are physically unable to read each other's data
([ADR-0002](adr/0002-database-per-service.md), `infrastructure/postgres/init-databases.sh`). Schemas are managed by
Flyway per service (`services/<service>/src/main/resources/db/migration`). Applied migrations are never edited.

| Database | Owner role | Service | Persistence style |
|---|---|---|---|
| `catalog_db` | `catalog_svc` | movie-search-service | Spring Data JPA (read-mostly, simple queries) |
| `reservation_db` | `reservation_svc` | reservation-service | `JdbcClient`, explicit SQL ([ADR-0009](adr/0009-jdbc-for-reservation-persistence.md)) |
| `notification_db` | `notification_svc` | notification-service | Spring Data JPA + native queries for claiming |
| `payment_db` | `payment_svc` | mock-payment-provider | Spring Data JPA + JdbcClient (idempotency, webhook outbox) |

## reservation_db: the source of truth for seats and money state

| Table | Purpose | Key constraints |
|---|---|---|
| `app_user` | Customers (seeded `md5('user-N')`, plus `admin-1`) | `email` unique |
| `screening` | Local projection of catalog screenings (id, start time) | PK |
| `screening_seat` | **Authoritative inventory**, one row per (screening, seat) | PK `(screening_id, seat_id)`; `ck_screening_seat_owner` |
| `reservation` | The booking aggregate and its state | status `CHECK`; FK to user and screening |
| `reservation_seat` | Seats of a reservation with price snapshot | `ux_reservation_seat_confirmed` partial unique |
| `reservation_transition` | Append-only audit of every state change | FK |
| `payment` | Merchant-side payment state, one per reservation | `reservation_id` unique; `provider_payment_id` unique |
| `payment_attempt` | Every provider call: operation, key, outcome, latency | FK |
| `idempotency_record` | API idempotency `(user_id, key)` with request hash | PK; FK `DEFERRABLE INITIALLY DEFERRED` |
| `outbox_event` | Transactional outbox (jsonb payload, lease columns) | status `CHECK` |
| `processed_webhook` | Webhook dedupe by provider event id | PK `event_id` |

### Invariants the database enforces by itself

The application is careful, but these hold even if it is not:

1. **A seat exists once per screening:** primary key `(screening_id, seat_id)`.
2. **A seat's state is consistent with its owner:**
   ```sql
   CHECK ((status = 'FREE'   AND reservation_id IS NULL     AND held_until IS NULL) OR
          (status = 'HELD'   AND reservation_id IS NOT NULL AND held_until IS NOT NULL) OR
          (status = 'BOOKED' AND reservation_id IS NOT NULL))
   ```
3. **A seat is confirmed for at most one reservation**, as a second independent guard against double booking:
   ```sql
   CREATE UNIQUE INDEX ux_reservation_seat_confirmed ON reservation_seat (screening_id, seat_id) WHERE confirmed;
   ```
4. **One payment per reservation:** `payment.reservation_id UNIQUE`.
5. **Valid states only:** `CHECK (status IN (...))` on reservation, payment, seat, outbox.
6. **Money is never negative:** `CHECK (amount_minor >= 0)`. Money is `BIGINT` minor units plus a `VARCHAR(3)` currency, never floating point.

### Indexes and the queries they serve

| Index | Query | Why partial |
|---|---|---|
| `ix_reservation_active_hold (held_until) WHERE status IN (holding states)` | `HoldExpiryJob`: expired holds, `FOR UPDATE SKIP LOCKED` | Only about 0.1% of rows are active holds; the index stays tiny |
| `ix_reservation_recovery (next_action_at) WHERE status IN (in-flight states)` | `SagaRecoveryJob` claims | Completed history is excluded |
| `ix_payment_reconcile (next_reconcile_at) WHERE status IN ('UNKNOWN','VOID_PENDING','REFUND_PENDING')` | `PaymentReconciler` claims | The queue is the index |
| `ix_outbox_pending (next_attempt_at) WHERE status = 'PENDING'` | Outbox relay claims | Delivered rows don't bloat it |
| `ix_reservation_user (user_id, created_at DESC)` | "My reservations" | n/a |
| `ix_screening_seat_reservation (reservation_id) WHERE reservation_id IS NOT NULL` | Release or confirm seats of a reservation | FREE seats (the majority) excluded |

The seat-map query (`WHERE screening_id = ?`) is served by the primary key prefix.

### Retention

`idempotency_record` rows expire after 24 h (`booking.idempotency-retention`) and are deleted in batches
(`ctid IN (SELECT … LIMIT n)`) to avoid long transactions. Delivered `outbox_event` rows are deleted after a retention period.
Reservations, transitions and payment attempts are kept as business records. At about 50 GB/year
([capacity](CAPACITY_ESTIMATION.md)) partitioning is unnecessary for years. The natural partition key would be the screening
date for `screening_seat`.

## catalog_db

`movie`, `cinema`, `hall`, `seat`, `screening`. Search uses `lower(title) LIKE :pattern ESCAPE '\'` backed by a
`pg_trgm` GIN index. User input is escaped (`%`, `_`, `\`) before being wrapped in wildcards. Seat and screening IDs are
deterministic (`md5('seat-hN-ROW-n')::uuid`, …) and identical in `reservation_db`. In production, inventory would be
provisioned from a `ScreeningScheduled` event; seeding both sides deterministically is a documented shortcut.

## notification_db

`processed_event (event_id PK)`, which is the idempotent consumer's memory, and `notification` (status `PENDING|SENT|FAILED`,
attempts, `next_attempt_at`, `last_error`). An event id is recorded and its notification created **in one transaction**.

## payment_db (mock provider)

`provider_payment` (`merchant_reference UNIQUE`: one payment per merchant order, even with a new idempotency key),
`provider_idempotency` (key → operation, request hash, stored response), `webhook_delivery` (provider-side outbox).

## Connection pools

Hikari, 10 connections per service instance, sized with Little's Law in
[CAPACITY_ESTIMATION.md §4](CAPACITY_ESTIMATION.md). `connection-timeout` is 2 s. Pool exhaustion is mapped to
**503 + Retry-After** (load shedding), not 500. That was a finding of the k6 contention run ([LOAD_TESTING.md](LOAD_TESTING.md)).
