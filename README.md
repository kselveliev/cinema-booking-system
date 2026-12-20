# Cinema Booking System

A production-oriented cinema booking backend in **Java 21 / Spring Boot 3.5**, built to demonstrate the hard parts of
backend engineering: **seat-level concurrency**, an **orchestrated payment saga** around an unreliable provider,
**idempotency**, a **transactional outbox**, and **Resilience4j** patterns, all verified by integration tests
against real PostgreSQL and Redis, live failure demos, and k6 load tests with honestly recorded results.

```mermaid
flowchart LR
    client([Client]) -->|JWT| gw[API Gateway<br/>rate limit, auth]
    gw --> search[Movie Search<br/>cache-aside]
    gw --> res[Reservation<br/>inventory + saga]
    search --> redis[(Redis)]
    search --> catdb[(catalog_db)]
    res --> resdb[(reservation_db)]
    res -->|idempotent calls| psp[Mock Payment Provider]
    psp -->|signed webhooks| res
    res -->|outbox| notif[Notification]
```

## Guarantees (and the evidence for them)

| Guarantee | Mechanism | Evidence |
|---|---|---|
| A seat is never sold twice | Atomic conditional `UPDATE … WHERE status='FREE'`, sorted lock order, all-or-nothing | 100-thread race gives `1 × 202, 99 × 409` (`SeatConcurrencyIT`, `demo-concurrency.sh`); k6 bursts of 200 users |
| A customer is never charged twice | Idempotency keys per payment step, provider dedupe by merchant reference, monotonic state | `PaymentResilienceIT`, `demo-reconciliation.sh` (lost response gives exactly 1 provider payment) |
| A timeout never loses money | `PAYMENT_UNKNOWN` + reconciler + HMAC webhooks | `FailureRecoveryIT`, `WebhookIT` |
| A provider outage doesn't strand seats | Circuit breaker, then fail fast with 503 **before** holding seats | `PaymentResilienceIT`, `demo-circuit-breaker.sh` |
| Confirmations are never lost | Transactional outbox, lease-based relay, idempotent consumer, dead letters + replay | `OutboxIT`, `NotificationIT` |
| Search survives Redis outages | Breaker + DB fallback behind a bulkhead | `MovieSearchIT` (stops the Redis container) |

## Quick start

Requirements: Docker with **6–8 GB RAM** allocated (the stack runs at about 3.5 GB; 4 GB works but is tight), Java 21 (only for
running tests outside Docker), `jq` and `openssl` for the demo scripts.

```bash
./scripts/init-env.sh              # generates .env with random local secrets (never committed)
docker compose up -d --build       # first build takes about 5 min
docker compose ps                  # wait until all services are healthy
./scripts/demo-booking.sh          # search, reserve, pay, confirm, notify
```

| URL | What |
|---|---|
| http://localhost:8080 | API gateway (all public traffic) |
| http://localhost:8082/swagger-ui/index.html | Reservation API (Swagger; also 8081 search, 8083 notification, 8084 provider) |
| http://localhost:3001 | Grafana, dashboard "Cinema Booking System" (user `admin`, password in `.env`) |
| http://localhost:9090 | Prometheus (alerts at `/alerts`) |

All ports bind to `127.0.0.1` only. Get a token for manual calls: `TOKEN=$(./scripts/dev-token.sh user-1)`.

## Demos

| Script | Shows |
|---|---|
| `demo-booking.sh` | Happy path with the full state transition log and the delivered notification |
| `demo-concurrency.sh [N]` | N users racing for one seat (default 100) |
| `demo-reconciliation.sh` | Provider charges but the response is lost: `PAYMENT_UNKNOWN`, reconciliation, one charge |
| `demo-circuit-breaker.sh` | Provider outage: breaker OPEN, 503 fail-fast, HALF_OPEN, CLOSED |
| `demo-notification-failure.sh` | Email outage: retries, dead letter, replay; booking unaffected |
| `check-invariants.sh` | Verifies booking invariants directly in the databases |
| `run-load-test.sh <scenario>` | k6 in Docker: `search-load`, `booking-contention`, `booking-throughput` |
| `reset.sh` | Stop and wipe all data |

Failure injection (dev only):
`curl -X POST localhost:8084/admin/failure-mode -H "Authorization: Bearer $PAYMENT_PROVIDER_API_KEY" -H 'Content-Type: application/json' -d '{"mode":"HTTP_503"}'`.
Modes: `DECLINE_ALL, HTTP_500, HTTP_503, HTTP_429, SLOW, TIMEOUT, RANDOM_TRANSIENT, OUTAGE, LOST_RESPONSE,
DELAYED_CONFIRMATION, DUPLICATE_WEBHOOKS, OUT_OF_ORDER_WEBHOOKS, REFUND_FAILURE`.

## Tests

```bash
./mvnw test        # unit tests, no Docker
./mvnw verify      # + integration tests (Testcontainers PostgreSQL/Redis, WireMock); Docker required
```

Integration tests cover the happy path, idempotency, a 100-thread seat race, overlapping multi-seat races, expiry vs
capture races, declines, retries, timeouts, circuit breaker open and recovery, bulkhead isolation, compensations (void,
refund), crash recovery, duplicate and out-of-order webhooks, signature checks, outbox dead letters and lease expiry,
idempotent consumption, Redis outage, rate limiting and routing security. See [docs/INTERVIEW_GUIDE.md](docs/INTERVIEW_GUIDE.md)
for current counts.

## Measured performance (laptop, Docker Desktop 4 GB VM; see caveats)

| Scenario | Result |
|---|---|
| Read path at estimated peak (60 RPS, 2 min) | 0% errors, p95 93 ms (warm) |
| Bookings at 10× estimated peak (12/s, 1 min) | 720/720 completed, 0 errors, create p95 233 ms, saga p95 950 ms (warm) |
| 200 users on 20 seats at once | never more than one winner per seat; overload shed as 503, never 500 |

The load tests found and fixed five real problems (500s on pool exhaustion, a breaker opened by a GC pause, rate-limiter
micro-burst rejections, …). Cold-start runs on the 4 GB VM were much worse; all numbers, including the failures, are in
[docs/LOAD_TESTING.md](docs/LOAD_TESTING.md).

## Documentation

| Document | Contents |
|---|---|
| [SYSTEM_DESIGN](docs/SYSTEM_DESIGN.md) | Requirements, architecture, **15 Mermaid diagrams**, decisions, limitations |
| [CAPACITY_ESTIMATION](docs/CAPACITY_ESTIMATION.md) | Traffic, storage, pool and bulkhead sizing (Little's Law) |
| [DATABASE_DESIGN](docs/DATABASE_DESIGN.md) | Schemas, constraints that enforce invariants, indexes |
| [CONCURRENCY_AND_LOCKING](docs/CONCURRENCY_AND_LOCKING.md) | Why the seat hold is correct; races; deadlocks |
| [RESILIENCE_PATTERNS](docs/RESILIENCE_PATTERNS.md) | Decorator order, error classification, read-path resilience |
| [SAGA_AND_COMPENSATION](docs/SAGA_AND_COMPENSATION.md) | Steps, compensations, crash recovery |
| [FAILURE_SCENARIOS](docs/FAILURE_SCENARIOS.md) | Every failure: behavior, how to reproduce, which test proves it |
| [API_DESIGN](docs/API_DESIGN.md) | Endpoints, errors, idempotency, webhooks, events |
| [OBSERVABILITY](docs/OBSERVABILITY.md) | Metrics, dashboard, alerts, tracing a booking |
| [LOAD_TESTING](docs/LOAD_TESTING.md) | k6 scenarios, all measured results, findings |
| [SECURITY](docs/SECURITY.md) | Threat model, controls with evidence, production gaps |
| [INTERVIEW_GUIDE](docs/INTERVIEW_GUIDE.md) | Pitch, 15-min demo, deep-dive Q&A |
| [ADRs](docs/adr/README.md) | 9 architecture decision records |
| [IMPLEMENTATION_PLAN](docs/IMPLEMENTATION_PLAN.md) | Phase checklist and **unresolved issues** |

## Tech stack

Java 21 · Spring Boot 3.5 · Spring Cloud Gateway (WebFlux) · Spring Data JPA / JdbcClient · PostgreSQL 16 · Flyway ·
Redis 7 · Resilience4j 2 · Micrometer / Prometheus / Grafana · springdoc-openapi · JUnit 5 · Mockito · Testcontainers ·
WireMock · Awaitility · k6 · Docker Compose · GitHub Actions. **Deliberately not used:** Kafka, Kubernetes, sharding
([ADR-0008](docs/adr/0008-no-kafka-kubernetes-sharding.md)).

## Project structure

```
services/
  api-gateway/            Spring Cloud Gateway: routing, JWT, rate limiting, correlation IDs
  movie-search-service/   catalog search, cache-aside, availability proxy
  reservation-service/    inventory, holds, saga, reconciler, outbox, webhooks
  notification-service/   idempotent consumer, mock email, retries, dead letters
  mock-payment-provider/  fake PSP with idempotency, webhooks, failure injection
libs/
  common/                 shared library: correlation IDs, internal auth, JWT, event contract (no domain logic)
infrastructure/           PostgreSQL init, Prometheus, Grafana
load-tests/               k6 scenarios
scripts/                  demos, tokens, invariants, load-test runner
docs/                     design docs and ADRs
.claude/                  Claude Code skills and agents used to build and review this project
```

Every service uses the same layered packages under its base package, which matches its folder
(`services/movie-search-service` → `com.cinema.moviesearch`); a service has only the layers it needs.
For example, `reservation-service`:

```
controller/   REST endpoints: reservations, admin, internal availability, payment webhooks
service/      business logic: BookingService (holds), BookingSaga, PaymentOutcomeApplier, outbox event writer
scheduler/    @Scheduled jobs: hold expiry, saga recovery, payment reconciliation, outbox relay
client/       payment provider client (Resilience4j) and its error classification
repository/   JDBC data access: reservations, seats, payments, idempotency, outbox, processed webhooks
model/        rows and state machines (ReservationStatus, PaymentStatus)
dto/          API request/response records
exception/    domain exceptions and the RFC 9457 GlobalExceptionHandler
config/       Spring wiring and @ConfigurationProperties
```

## Known limitations

Single PostgreSQL without HA; HS256 shared-secret JWTs minted by a dev script; static internal token instead of mTLS;
inventory seeded instead of provisioned by catalog events; the gateway rate limiter adds latency when Redis is down; load
numbers come from one laptop. Full list: [docs/IMPLEMENTATION_PLAN.md](docs/IMPLEMENTATION_PLAN.md#unresolved-issues).

---

Portfolio project; not affiliated with any real cinema or payment provider. Licensed under the [MIT License](LICENSE).
