# Interview Guide

How to present this project in a senior or staff backend interview: a 2-minute pitch, a 15-minute live demo, and
prepared answers for the deep-dive questions interviewers actually ask. Each answer points at code or a test.

## 2-minute pitch

> "It's a cinema booking backend in Java 21 and Spring Boot 3.5, five services. The interesting part isn't the CRUD,
> it's three hard problems. **First**, never selling a seat twice under bursts: I use an atomic conditional UPDATE in
> PostgreSQL, with sorted lock order and all-or-nothing rollback. A 100-thread test and k6 bursts of 200 users show exactly
> one winner per seat. **Second**, an unreliable payment provider: an orchestrated saga where a timeout is never
> treated as failure. It becomes PAYMENT_UNKNOWN and is resolved by a reconciler or signed webhooks, with idempotency
> keys on every call, so there are no lost charges and no double charges. **Third**, reliable notifications through a
> transactional outbox. I wrapped the provider in Resilience4j and load-tested it with k6. The load tests found five real
> problems, including a circuit breaker that opened on a GC pause. The fixes and the before-and-after numbers are documented."

## 15-minute live demo

Preparation: `./scripts/init-env.sh && docker compose up -d --build` (about 5 minutes the first time), then open Grafana at
`http://localhost:3001` (dashboard "Cinema Booking System").

| Min | Show | Command | Talking point |
|---|---|---|---|
| 0–2 | Architecture | [SYSTEM_DESIGN.md](SYSTEM_DESIGN.md) diagrams 1, 3 | Boundaries drawn by consistency needs ([ADR-0001](adr/0001-architecture-style.md)) |
| 2–4 | Happy path | `./scripts/demo-booking.sh` | 202 then polling; the transition log shows every step and its source |
| 4–6 | Double booking | `./scripts/demo-concurrency.sh` | `1 × 202, 99 × 409`; explain EvalPlanQual under READ COMMITTED |
| 6–9 | Lost payment response | `./scripts/demo-reconciliation.sh` | `PAYMENT_UNKNOWN` → reconciler → COMPLETED, provider shows **1** payment |
| 9–12 | Provider outage | `./scripts/demo-circuit-breaker.sh` + Grafana breaker panel | Fail fast at the edge: 503 **before** holding seats; HALF_OPEN probes |
| 12–14 | Email outage | `./scripts/demo-notification-failure.sh` | Booking unaffected; dead letter; replay |
| 14–15 | Proof | `./scripts/check-invariants.sh` | Invariants checked in the DB, including across databases |

## Deep-dive questions

### Concurrency

**"How do you prevent double booking?"**
`UPDATE screening_seat SET status='HELD' … WHERE … AND status='FREE'`, checking the row count
(`SeatInventoryRepository.holdSeat`). Under READ COMMITTED, a blocked updater re-evaluates the WHERE on the new row
version after the lock holder commits, so it is a database-level compare-and-set. Backups: a `CHECK` constraint on
seat state and owner, and a partial unique index on confirmed seats. → [CONCURRENCY_AND_LOCKING.md](CONCURRENCY_AND_LOCKING.md)

**"Why not optimistic locking / SERIALIZABLE / Redis locks?"** → [ADR-0003](adr/0003-seat-locking-strategy.md). In short:
retry storms, serialization-failure loops, and a second source of truth whose safety depends on timing.

**"Two users each book seats {A,B} and {B,A}. Deadlock?"** No. Seats are sorted before locking, so there is one global order.
40P01 still gets bounded retries as a safety net. `SeatConcurrencyIT` saw 0 deadlocks.

**"What if the hold expires exactly when payment captures?"** Both paths lock the reservation row and transition
conditionally. If expiry wins, confirm finds no HELD seats it owns, and the captured payment is refunded. Tested 5× in a
loop (`SeatConcurrencyIT.expiryRacingPaymentConfirmationAlwaysEndsConsistent`).

### Payments and distributed transactions

**"The payment call times out. What do you do?"** Retry with the **same idempotency key**. If it is still ambiguous, go to
`PAYMENT_UNKNOWN`, keep the seats held, and let the webhook or reconciler find the truth.
Never FAILED, because a timeout is not a decline. → [ADR-0006](adr/0006-payment-unknown-and-reconciliation.md)

**"How do you guarantee no double charge?"** Deterministic keys per step (`{id}:auth`), provider-side idempotency, one
provider payment per merchant reference, and monotonic state application. Demonstrated live with `LOST_RESPONSE`.

**"Why a saga and not 2PC?"** The PSP is a third party; you can't enlist it in XA. The saga keeps every local
transaction short and makes compensation explicit. Orchestration over choreography because one service owns the
workflow. → [ADR-0004](adr/0004-orchestrated-saga.md)

**"Webhooks arrive duplicated and out of order."** Dedupe by event id in the same transaction as the effect; payment
transitions are monotonic, so a stale `authorized` after `captured` is ignored. `WebhookIT`.

**"The service crashes after charging but before confirming."** `PAYMENT_CAPTURED` is persisted, so `SagaRecoveryJob` runs
confirm. A crash during the call leaves `AUTH_PENDING`; after 60 s it is presumed dead, goes to UNKNOWN, and is reconciled.
Verified live by `docker compose kill` mid-authorization: one charge, COMPLETED. → [FAILURE_SCENARIOS.md](FAILURE_SCENARIOS.md)

### Resilience

**"Explain your Resilience4j decorator order."** Retry(CircuitBreaker(RateLimiter(Bulkhead(call)))) plus an overall
deadline. The bulkhead is innermost so permits aren't held during backoff. The breaker is inside retry so it sees every attempt and
stops the retry loop when open. → [RESILIENCE_PATTERNS.md](RESILIENCE_PATTERNS.md)

**"What did load testing teach you?"** (A strong answer, because it's real.) A count-based 20-call breaker window spanned
under a second at peak load, so one 3.4 s SerialGC pause in the provider opened the breaker with zero actual failures. I
fixed it with a 10 s time-based window and G1. Also: a rate limiter with zero wait turned micro-bursts into 5 s saga delays,
and pool exhaustion returned 500 instead of a retryable 503. → [LOAD_TESTING.md](LOAD_TESTING.md)

**"Redis goes down."** The search breaker opens and reads go to PostgreSQL behind a bulkhead, which sheds with 503. Readiness
ignores Redis. The gateway rate limiter fails open (a deliberate trade-off), which costs about 300 ms per request; that's a
known limitation.

### Scale and evolution

**"How would this handle 100× traffic?"** Reads: more search replicas, a CDN for the catalog, read replicas.
Writes are about 120/s, still one primary. The real problem is **hot screenings** (premieres): add a virtual waiting room per
screening at the gateway so the lock queue stays bounded. Then Kafka + CDC from the outbox if many consumers appear.
→ [ADR-0008](adr/0008-no-kafka-kubernetes-sharding.md)

**"Why no Kafka?"** About 1 event/s. The outbox gives atomicity with the state change, which Kafka alone doesn't.
The migration path is CDC from the same table.

**"Weakest parts of the design?"** A single PostgreSQL with no HA; HS256 shared-secret JWTs; inventory seeded rather than
event-provisioned; the gateway rate limiter's Redis-down latency; laptop-only load numbers. All are listed in
[IMPLEMENTATION_PLAN.md](IMPLEMENTATION_PLAN.md#unresolved-issues).

## Numbers to remember (all measured or derived in the docs)

| Fact | Value |
|---|---|
| Peak read RPS (estimate) | 58 |
| Peak booking writes (estimate) | 1.2/s |
| Search p95 at peak, warm (laptop) | 93 ms |
| Booking throughput tested | 12/s (10× peak), 0 errors, create p95 233 ms, saga p95 950 ms |
| 100-user race | 1 × 202, 99 × 409 |
| Hikari pool | 10 per instance (Little's Law) |
| Payment bulkhead | 25 concurrent |
| Hold TTL / lock timeout | 10 min / 2 s |
| Tests | 64 integration (Testcontainers + WireMock) + 57 unit |
