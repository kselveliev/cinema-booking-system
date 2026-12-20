# System Design: Cinema Booking System

> Scope: a production-oriented booking backend whose hard problems are **seat-level concurrency**, an
> **unreliable external payment provider**, and **reliable side effects** (notifications), not CRUD.
> Every claim in this document is backed by code and, where stated, by a test or a measured run.

Related: [Capacity estimation](CAPACITY_ESTIMATION.md) · [Database design](DATABASE_DESIGN.md) ·
[Concurrency](CONCURRENCY_AND_LOCKING.md) · [Resilience](RESILIENCE_PATTERNS.md) · [Saga](SAGA_AND_COMPENSATION.md) ·
[Failure scenarios](FAILURE_SCENARIOS.md) · [API](API_DESIGN.md) · [Observability](OBSERVABILITY.md) ·
[Load testing](LOAD_TESTING.md) · [Security](SECURITY.md) · [ADRs](adr/)

## 1. Requirements

**Functional:** search movies, cinemas and screenings; view a seat map; reserve 1–10 seats with a
time-limited hold; pay (authorize then capture); receive a confirmation; cancel with a refund; see your own reservations and their history.

**Non-functional:**

| Requirement | Target | How it is met |
|---|---|---|
| No double booking | 0, absolute | Conditional SQL in PostgreSQL, the single source of truth ([ADR-0003](adr/0003-seat-locking-strategy.md)) |
| No duplicate charge | 0, absolute | Idempotency keys per payment step, plus provider-side unique merchant reference |
| Booking availability | Degrades, never lies | Fail fast (503) when payments are down instead of holding seats you cannot sell |
| Read latency p95 | < 300 ms at peak (58 RPS) | Cache-aside in Redis; measured warm p95 93 ms ([load testing](LOAD_TESTING.md)) |
| Ambiguous payments | Always converge | `PAYMENT_UNKNOWN`, reconciler, webhooks ([ADR-0006](adr/0006-payment-unknown-and-reconciliation.md)) |
| Notifications | At least once, deduplicated | Transactional outbox + idempotent consumer ([ADR-0005](adr/0005-transactional-outbox.md)) |

Scale from [capacity estimation](CAPACITY_ESTIMATION.md): about 5.8 read RPS on average and 58 at peak; 1.2 booking
writes/s at peak. That fits a single PostgreSQL primary, so Kafka, Kubernetes and sharding are deliberately absent
([ADR-0008](adr/0008-no-kafka-kubernetes-sharding.md)).

## 2. Architecture overview

### Diagram 1: System context

```mermaid
flowchart LR
    customer([Customer app]) -->|HTTPS + JWT| gw[API Gateway]
    admin([Operator]) -->|JWT with ADMIN role| gw
    gw --> search[Movie Search Service]
    gw --> res[Reservation Service]
    search -->|internal token| res
    res -->|Idempotency-Key, API key| psp[(Payment Provider<br/>mock PSP)]
    psp -->|HMAC-signed webhooks| res
    res -->|outbox relay, internal token| notif[Notification Service]
    notif --> mail([Email provider<br/>mock])
```

### Diagram 2: Containers and data ownership

```mermaid
flowchart TB
    subgraph edge[Edge]
        gw[api-gateway :8080<br/>Spring Cloud Gateway WebFlux]
    end
    subgraph services[Services]
        search[movie-search-service :8081]
        res[reservation-service :8082]
        notif[notification-service :8083]
        psp[mock-payment-provider :8084]
    end
    subgraph data[Data]
        redis[(Redis 7<br/>cache + rate-limit buckets)]
        pg[(PostgreSQL 16)]
        catalog[(catalog_db)]
        resdb[(reservation_db)]
        notifdb[(notification_db)]
        paydb[(payment_db)]
    end
    gw --> redis
    gw --> search
    gw --> res
    search --> redis
    search --> catalog
    res --> resdb
    notif --> notifdb
    psp --> paydb
    pg --- catalog
    pg --- resdb
    pg --- notifdb
    pg --- paydb
```

Each service has its own database and login role. `PUBLIC` is revoked, so a service *cannot* connect to
another service's database ([ADR-0002](adr/0002-database-per-service.md)). One PostgreSQL instance hosts all four
for laptop economy; moving a database to its own server is a configuration change.

Services live in `services/`, the shared library in `libs/common`.

| Module | Responsibility |
|---|---|
| `api-gateway` | Allow-listed routing, JWT validation, Redis token-bucket rate limiting (429), correlation IDs, access log. `/internal/**` is never routed. |
| `movie-search-service` | Catalog search, cache-aside with stampede protection, seat-map proxy with a stale fallback |
| `reservation-service` | Seat inventory (authoritative), holds, state machines, payment saga, reconciler, outbox, webhooks |
| `notification-service` | Idempotent event consumer, mock email, retry with backoff, dead letters, replay |
| `mock-payment-provider` | Realistic fake PSP: idempotency keys, signed webhooks, failure injection (dev profile only) |
| `common` | Correlation IDs, internal-token filter, JWT decoding, event contract. **No domain logic.** |

## 3. The booking flow

### Diagram 3: Happy path

```mermaid
sequenceDiagram
    autonumber
    actor C as Customer
    participant G as Gateway
    participant R as Reservation Service
    participant DB as reservation_db
    participant P as Payment Provider
    participant N as Notification Service
    C->>G: POST /api/v1/reservations (Idempotency-Key)
    G->>R: forward (JWT re-validated)
    R->>DB: TX1 idempotency record + conditional seat holds + reservation + payment row
    R-->>C: 202 Accepted, status SEATS_HELD
    Note over R: saga continues asynchronously
    R->>DB: TX claim: SEATS_HELD to PAYMENT_PENDING, payment AUTH_PENDING
    R->>P: authorize (key id:auth), no transaction open
    P-->>R: 201 AUTHORIZED
    R->>DB: TX apply: PAYMENT_AUTHORIZED
    R->>P: capture (key id:capture)
    P-->>R: 200 CAPTURED
    R->>DB: TX confirm: seats HELD to BOOKED, COMPLETED, outbox event
    R->>N: outbox relay POST /internal/events
    N-->>C: confirmation email (mock)
    C->>G: GET /api/v1/reservations/id
    G-->>C: COMPLETED
```

The `202 Accepted` is deliberate. The client gets an immediate, honest answer ("your seats are held") and polls for
the outcome. No HTTP request thread waits on the payment provider, so a slow provider cannot exhaust request
threads ([ADR-0004](adr/0004-orchestrated-saga.md)).

### Diagram 4: Seat hold under contention

```mermaid
sequenceDiagram
    participant A as Request A
    participant B as Request B
    participant DB as PostgreSQL
    A->>DB: BEGIN, SET LOCAL lock_timeout 2s
    B->>DB: BEGIN, SET LOCAL lock_timeout 2s
    A->>DB: UPDATE screening_seat SET status HELD WHERE seat X AND status FREE
    DB-->>A: 1 row (row lock on X)
    B->>DB: same UPDATE for seat X
    Note over B,DB: B blocks on A's row lock
    A->>DB: COMMIT
    DB-->>B: WHERE re-evaluated on the new row version: status is HELD, 0 rows
    B->>DB: ROLLBACK (all seats of B released)
    Note over B: 409 Conflict, seat unavailable
```

Under READ COMMITTED, PostgreSQL re-checks the `WHERE` clause against the committed row after the lock is
released. That makes the conditional update an atomic compare-and-set. Multi-seat requests lock seats in sorted
order (no lock-order deadlocks), and any zero-row update rolls back the whole request (all or nothing). Details:
[CONCURRENCY_AND_LOCKING.md](CONCURRENCY_AND_LOCKING.md).

## 4. State machines

### Diagram 5: Reservation

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> SEATS_HELD: seats held (same TX)
    PENDING --> FAILED
    SEATS_HELD --> PAYMENT_PENDING: authorize claimed
    SEATS_HELD --> EXPIRED: hold elapsed
    SEATS_HELD --> CANCELLED: user cancel
    SEATS_HELD --> FAILED
    PAYMENT_PENDING --> SEATS_HELD: call not attempted (breaker open)
    PAYMENT_PENDING --> PAYMENT_AUTHORIZED
    PAYMENT_PENDING --> PAYMENT_CAPTURED: webhook ahead of response
    PAYMENT_PENDING --> PAYMENT_UNKNOWN: timeout or I/O error
    PAYMENT_PENDING --> FAILED: declined
    PAYMENT_PENDING --> EXPIRED
    PAYMENT_UNKNOWN --> PAYMENT_AUTHORIZED: reconciled
    PAYMENT_UNKNOWN --> PAYMENT_CAPTURED: reconciled
    PAYMENT_UNKNOWN --> SEATS_HELD: provider has no record
    PAYMENT_UNKNOWN --> FAILED
    PAYMENT_UNKNOWN --> EXPIRED
    PAYMENT_AUTHORIZED --> PAYMENT_CAPTURED
    PAYMENT_AUTHORIZED --> PAYMENT_UNKNOWN: capture ambiguous
    PAYMENT_AUTHORIZED --> FAILED: capture rejected, void
    PAYMENT_AUTHORIZED --> EXPIRED
    PAYMENT_CAPTURED --> COMPLETED: seats confirmed
    PAYMENT_CAPTURED --> REFUND_PENDING: seats lost
    COMPLETED --> REFUND_PENDING: user cancel
    EXPIRED --> REFUND_PENDING: late capture found
    FAILED --> REFUND_PENDING: late capture found
    CANCELLED --> REFUND_PENDING: late capture found
    REFUND_PENDING --> REFUNDED
    COMPLETED --> [*]
    REFUNDED --> [*]
```

The transition table lives in `ReservationStatus`. Every change is a conditional
`UPDATE … WHERE status = :expected` and is appended to `reservation_transition` (audit trail, exposed at
`GET /api/v1/reservations/{id}/transitions`).

### Diagram 6: Payment (merchant-side view)

```mermaid
stateDiagram-v2
    [*] --> NEW
    NEW --> AUTH_PENDING: authorize claimed
    NEW --> ABANDONED: hold expired before call
    AUTH_PENDING --> AUTHORIZED
    AUTH_PENDING --> CAPTURED
    AUTH_PENDING --> DECLINED
    AUTH_PENDING --> UNKNOWN: timeout or stale in-flight
    AUTH_PENDING --> NEW: not attempted
    AUTH_PENDING --> ABANDONED
    UNKNOWN --> AUTHORIZED: lookup or webhook
    UNKNOWN --> CAPTURED
    UNKNOWN --> DECLINED
    UNKNOWN --> NEW: provider has no record
    UNKNOWN --> VOID_PENDING
    UNKNOWN --> REFUND_PENDING
    AUTHORIZED --> CAPTURE_PENDING
    AUTHORIZED --> VOID_PENDING: compensation
    CAPTURE_PENDING --> CAPTURED
    CAPTURE_PENDING --> UNKNOWN
    CAPTURE_PENDING --> VOID_PENDING: capture rejected
    ABANDONED --> VOID_PENDING: late authorization
    ABANDONED --> REFUND_PENDING: late capture
    CAPTURED --> REFUND_PENDING
    VOID_PENDING --> VOIDED
    REFUND_PENDING --> REFUNDED
    DECLINED --> [*]
    VOIDED --> [*]
    REFUNDED --> [*]
```

Payment transitions are **monotonic**: `PaymentOutcomeApplier` ignores a fact that would move a payment
backwards (for example an `authorized` webhook arriving after `captured`). That single rule makes duplicate and
out-of-order webhooks safe.

## 5. Saga and compensation

### Diagram 7: Orchestration and compensations

```mermaid
flowchart TD
    start([SEATS_HELD]) --> auth{Authorize}
    auth -->|success| authd[PAYMENT_AUTHORIZED]
    auth -->|declined| fail1[FAILED + release seats]
    auth -->|timeout or 5xx after retries| unk[PAYMENT_UNKNOWN]
    auth -->|breaker open or bulkhead full| back[back to SEATS_HELD, retry later]
    unk -->|reconciler or webhook| auth2{Provider truth}
    auth2 -->|AUTHORIZED| authd
    auth2 -->|CAPTURED| capd
    auth2 -->|not found| start
    auth2 -->|DECLINED| fail1
    authd --> cap{Capture}
    cap -->|success| capd[PAYMENT_CAPTURED]
    cap -->|rejected| void[void authorization, FAILED]
    cap -->|ambiguous| unk
    capd --> confirm{Confirm seats, conditional on owner and HELD}
    confirm -->|ok| done([COMPLETED + outbox event])
    confirm -->|seats no longer held| refund[REFUND_PENDING, refund]
    start -.->|hold elapsed| exp[EXPIRED + release seats]
    exp -.->|late authorization found| void2[void]
    exp -.->|late capture found| refund
```

Each step is **claim (short TX), then remote call (no TX), then apply (short TX)**. Background jobs re-drive
anything left behind by a crash. Full analysis: [SAGA_AND_COMPENSATION.md](SAGA_AND_COMPENSATION.md).

### Diagram 8: Lost response and reconciliation

```mermaid
sequenceDiagram
    participant R as Reservation Service
    participant P as Payment Provider
    participant J as PaymentReconciler
    R->>P: authorize (key id:auth)
    P->>P: charge committed
    P--xR: response lost (read timeout)
    R->>R: retry same key (idempotent), times out again
    R->>R: PAYMENT_UNKNOWN, never FAILED
    J->>P: GET /v1/payments?merchantReference=id
    P-->>J: AUTHORIZED, pay_123
    J->>R: apply fact: PAYMENT_AUTHORIZED
    R->>P: capture (key id:capture)
    R->>R: COMPLETED, exactly one charge
```

Verified both in `FailureRecoveryIT` / `PaymentResilienceIT` and on the live stack with
`scripts/demo-reconciliation.sh` (provider failure mode `LOST_RESPONSE`).

### Diagram 9: Webhook processing

```mermaid
sequenceDiagram
    participant P as Payment Provider
    participant W as PaymentWebhookController
    participant DB as reservation_db
    P->>W: POST /api/v1/payments/webhooks, X-Signature t=..,v1=..
    W->>W: verify HMAC-SHA256 and timestamp within 5 min
    alt invalid signature
        W-->>P: 401
    else valid
        W->>DB: TX insert processed_webhook ON CONFLICT DO NOTHING
        alt duplicate event id
            W-->>P: 200 duplicate
        else new
            W->>DB: same TX apply provider state (monotonic)
            W-->>P: 200 processed
        end
    end
```

## 6. Reliable side effects

### Diagram 10: Transactional outbox

```mermaid
sequenceDiagram
    participant S as Saga confirm TX
    participant O as outbox_event
    participant Pub as OutboxPublisher
    participant N as Notification Service
    S->>O: INSERT event (same TX as COMPLETED)
    loop every 500 ms
        Pub->>O: claim batch: FOR UPDATE SKIP LOCKED, set lease, COMMIT
        Pub->>N: POST /internal/events (no TX open)
        alt 2xx
            Pub->>O: mark DELIVERED (owner-guarded)
        else error
            Pub->>O: attempts+1, next_attempt_at with backoff, DEAD at max
        end
    end
```

Delivery is at least once. The consumer deduplicates by `eventId` ([ADR-0005](adr/0005-transactional-outbox.md)).

### Diagram 11: Notification lifecycle

```mermaid
stateDiagram-v2
    [*] --> PENDING: event accepted (processed_event + notification, one TX)
    PENDING --> SENT: email ok
    PENDING --> PENDING: email failed, backoff 1s 2s 4s 8s
    PENDING --> FAILED: max attempts (dead letter)
    FAILED --> PENDING: operator replay
    SENT --> [*]
```

## 7. Read path

### Diagram 12: Cache-aside with stampede protection

```mermaid
flowchart TD
    req[GET /api/v1/movies?name=..] --> cb{Redis breaker closed?}
    cb -->|no| bh
    cb -->|yes| get[GET key with generation prefix]
    get -->|hit| ret[return cached]
    get -->|miss| lock{SET NX PX lock}
    lock -->|acquired| bh{cacheLoader bulkhead permit?}
    lock -->|not acquired| wait[short wait, re-read cache] --> get2{hit?}
    get2 -->|yes| ret
    get2 -->|no| bh
    bh -->|no| shed[503 + Retry-After: shed load, protect PostgreSQL]
    bh -->|yes| db[(catalog_db)]
    db --> put[SET with TTL + jitter, release lock via compare-and-delete Lua]
    put --> ret2[return]
```

Redis is an optimization, never a correctness dependency. If Redis is down, the breaker opens and reads go to
PostgreSQL behind a bulkhead. Verified in `MovieSearchIT` by stopping the Redis container.

## 8. Resilience

### Diagram 13: Payment client decorator chain

```mermaid
flowchart LR
    caller[Saga step] --> deadline[Overall deadline 8 s]
    deadline --> retry[Retry: 3 attempts, exponential backoff + jitter, transient only]
    retry --> cb[CircuitBreaker: 10 s time window, 50% failures or 80% slow]
    cb --> rl[RateLimiter: 50 calls/s, wait at most 500 ms]
    rl --> bh[Bulkhead: 25 concurrent, 100 ms wait]
    bh --> http[HTTP call: connect 1 s, read 2 s]
    http --> psp[(Provider)]
```

Why this order, and which exceptions each layer records or ignores: [RESILIENCE_PATTERNS.md](RESILIENCE_PATTERNS.md).

## 9. Data model

### Diagram 14: reservation_db core tables

```mermaid
erDiagram
    APP_USER ||--o{ RESERVATION : places
    SCREENING ||--o{ SCREENING_SEAT : has
    SCREENING ||--o{ RESERVATION : for
    RESERVATION ||--o{ RESERVATION_SEAT : contains
    RESERVATION ||--o{ RESERVATION_TRANSITION : audits
    RESERVATION ||--|| PAYMENT : paid_by
    PAYMENT ||--o{ PAYMENT_ATTEMPT : logs
    RESERVATION ||--o{ OUTBOX_EVENT : emits
    SCREENING_SEAT {
        uuid screening_id PK
        uuid seat_id PK
        varchar status "FREE HELD BOOKED"
        uuid reservation_id FK
        timestamptz held_until
        bigint version
    }
    RESERVATION {
        uuid id PK
        uuid user_id FK
        varchar status
        timestamptz held_until
        timestamptz next_action_at
    }
    PAYMENT {
        uuid id PK
        uuid reservation_id UK
        varchar status
        varchar provider_payment_id
        timestamptz next_reconcile_at
    }
    IDEMPOTENCY_RECORD {
        uuid user_id PK
        varchar idempotency_key PK
        varchar request_hash
        uuid reservation_id
    }
```

Full schema, constraints and indexes: [DATABASE_DESIGN.md](DATABASE_DESIGN.md).

## 10. Observability

### Diagram 15: Telemetry pipeline

```mermaid
flowchart LR
    subgraph svc[Each service]
        mm[Micrometer metrics] --> act[/actuator/prometheus/]
        logs[JSON logs: traceId, spanId, correlationId]
    end
    act -->|scrape 5 s| prom[(Prometheus)]
    prom --> rules[alert-rules.yml]
    prom --> graf[Grafana dashboard: Cinema Booking System]
    logs --> stdout[container stdout, docker compose logs]
```

Business metrics (active holds, `PAYMENT_UNKNOWN` count, reconciliation backlog, outbox backlog and dead letters,
compensations), plus the alerts that page on them: [OBSERVABILITY.md](OBSERVABILITY.md).

## 11. Key design decisions

| Decision | Alternative rejected | Why | ADR |
|---|---|---|---|
| Microservices with DB per service | Modular monolith | Portfolio goal is to show service boundaries; boundaries chosen where consistency needs differ | [0001](adr/0001-architecture-style.md), [0002](adr/0002-database-per-service.md) |
| Conditional UPDATE seat holds | Redis locks, SERIALIZABLE, optimistic version retry | Single round trip, no lock service, no retry storms | [0003](adr/0003-seat-locking-strategy.md) |
| Orchestrated saga | Choreography over a broker | Explicit, auditable state machine; no broker to operate | [0004](adr/0004-orchestrated-saga.md) |
| Transactional outbox, HTTP relay | Dual writes, Kafka | Atomic with the state change; volume is about 1 event/s | [0005](adr/0005-transactional-outbox.md) |
| `PAYMENT_UNKNOWN` + reconciliation | Treat timeout as failure | A timeout is not a decline; failing would strand charged customers | [0006](adr/0006-payment-unknown-and-reconciliation.md) |
| Cache-aside with stampede lock | Read-through, write-through | Catalog is read-heavy and tolerates seconds of staleness | [0007](adr/0007-caching-strategy.md) |
| No Kafka, Kubernetes or sharding | Add them "for scale" | 1.2 writes/s at peak; they would add failure modes, not capacity | [0008](adr/0008-no-kafka-kubernetes-sharding.md) |
| JdbcClient in reservation-service, JPA elsewhere | JPA everywhere | Locking SQL must be explicit and reviewable | [0009](adr/0009-jdbc-for-reservation-persistence.md) |

## 12. Known limitations

See [IMPLEMENTATION_PLAN.md](IMPLEMENTATION_PLAN.md#unresolved-issues) for the live list. The main ones:
one PostgreSQL instance (no HA or replicas), a shared HS256 secret for JWTs (production would use an identity provider with
asymmetric keys), inventory seeded rather than provisioned by catalog events, and load numbers measured on a 4 GB
Docker laptop VM only.
