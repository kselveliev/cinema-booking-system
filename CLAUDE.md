# CLAUDE.md: Cinema Booking System

Guidance for Claude Code (and humans) working in this repository.

## Project overview

A production-oriented cinema booking system that demonstrates seat-level concurrency control, an orchestrated
payment Saga, a transactional outbox, and Resilience4j patterns around an unreliable payment provider.
It is a **portfolio and teaching project**. Correctness and clarity of reasoning beat feature count.

Start with `docs/SYSTEM_DESIGN.md`. The progress checklist is `docs/IMPLEMENTATION_PLAN.md`.

## Non-negotiable rules

1. **Never compromise booking consistency.** PostgreSQL `reservation_db.screening_seat` is the only source of
   truth for seat state. A seat may be BOOKED by at most one reservation. Redis is never consulted for correctness.
2. **Never hold a database transaction or row lock while calling a remote service.** That includes the payment
   provider, the notification service, Redis-backed locks, and anything else that does network I/O.
   Transactions are short and local: read, decide, conditional update, commit.
3. **Never retry a payment operation without idempotency protection.** Every provider call carries an
   `Idempotency-Key` derived from the reservation (`{reservationId}:auth`, `{reservationId}:capture`, …).
4. **Never treat a payment timeout as a definitive failure.** An ambiguous outcome becomes `PAYMENT_UNKNOWN`
   and is resolved by the reconciler (status lookup) or by a webhook. Only an explicit decline or permanent error is a failure.
5. **Never fake success.** A reservation is `COMPLETED` only after a captured payment *and* a successful
   conditional seat confirmation in one transaction.
6. **Never introduce infrastructure without written justification** (an ADR in `docs/adr/`). Kafka,
   Kubernetes and sharding are deliberately absent; see ADR-0008.
7. **Never claim tests passed without running them.** Report the real command and result. Never invent
   benchmark numbers.
8. **Keep documentation synchronized with the implementation**, especially the Mermaid diagrams in
   `docs/SYSTEM_DESIGN.md` and the state machines.
9. **Prefer simple, maintainable solutions.** Add an abstraction only when a second real use exists.

## Modules

Services live in `services/`, the shared library in `libs/`. A module's base package is its folder name without
`-service` and without hyphens (`movie-search-service` → `com.cinema.moviesearch`).

| Folder | Base package | Responsibility | Owns data |
|---|---|---|---|
| `libs/common` | `com.cinema.common` | Correlation IDs, internal-token filter, JWT decoding, `BookingEvent` contract, logging config. **No domain logic.** | n/a |
| `services/api-gateway` | `com.cinema.apigateway` | Routing, JWT validation, Redis rate limiting (429), correlation IDs, access log | Redis (rate buckets) |
| `services/movie-search-service` | `com.cinema.moviesearch` | Movie, cinema and screening search; cache-aside; availability proxy | `catalog_db` |
| `services/reservation-service` | `com.cinema.reservation` | Seat inventory, holds, reservation and payment state machines, Saga, reconciler, outbox | `reservation_db` |
| `services/notification-service` | `com.cinema.notification` | Idempotent event consumer, mock email, retry with backoff, dead letters, replay | `notification_db` |
| `services/mock-payment-provider` | `com.cinema.mockpaymentprovider` | Fake external PSP: authorize, capture, cancel, refund, status, webhooks, failure injection | `payment_db` |

Other top-level folders: `config/` (Checkstyle, SpotBugs), `infrastructure/` (PostgreSQL init, Prometheus, Grafana),
`load-tests/` (k6), `scripts/` (demos and tooling), `docs/` (design docs and ADRs).

A service **never** reads or writes another service's database. Cross-service data flows over HTTP APIs or events.

## Build and test commands

```bash
./mvnw clean verify                         # unit + integration tests (Docker required for Testcontainers)
./mvnw test                                 # unit tests only (no Docker)
./mvnw -pl :reservation-service -am verify  # one module and its dependencies
./mvnw -Pstatic-analysis verify -DskipTests # Checkstyle + SpotBugs (Medium threshold)
./scripts/scan-dependencies.sh              # CycloneDX SBOM + OSV-Scanner (needs Docker)
./scripts/validate-docs.sh                  # links/anchors + render every Mermaid diagram (needs Docker)
docker compose up --build                   # full stack
docker compose down -v                      # stop and wipe volumes
./scripts/demo-booking.sh                   # end-to-end demo (see scripts/)
```

Unit tests are `*Test.java` (Surefire). Integration tests are `*IT.java` (Failsafe, Testcontainers).

## Coding conventions

- Java 21: records for DTOs and value types, sealed interfaces for outcome types, `switch` pattern matching.
- Constructor injection only. No field `@Autowired`.
- Every service uses the same **layered** package layout under its base package (only the layers it needs):
  `controller` (REST endpoints) · `service` (business logic, saga) · `repository` (data access) ·
  `model` (entities, rows, state enums) · `dto` (API request/response records) · `client` (outbound calls) ·
  `scheduler` (`@Scheduled` jobs) · `exception` (exceptions + `GlobalExceptionHandler`) · `config` (Spring wiring,
  `@ConfigurationProperties`) · `filter` (servlet/gateway filters). The `*Application` class stays in the base package.
- Money is `long amountMinor` plus a `String currency`. Never `double`.
- Time comes from an injected `java.time.Clock` so tests can control expiry.
- Errors are RFC 9457 Problem Details (`ProblemDetail`) with a stable `type` URI.
- Never log full JWTs, internal tokens, webhook secrets or email addresses. Mask them via the existing helpers.

## Database migration conventions

- Flyway, per service, in `services/<service>/src/main/resources/db/migration`, named `V{n}__{description}.sql`.
- **Never edit an applied migration**. Add a new one instead.
- Each migration ships with its constraints and indexes. Every table has `created_at`, and mutable tables have `updated_at`.
- Seed data uses deterministic UUIDs (`md5(...)::uuid`) so that catalog and inventory IDs agree across databases.
- All SQL is parameterized. String concatenation in queries is forbidden.

## Transaction boundaries

| Operation | Transaction contents |
|---|---|
| Create reservation | idempotency record + conditional seat holds + reservation + payment row |
| Each saga step | conditional state transition + its side records; **no** network I/O |
| Confirm booking | seats HELD→BOOKED (conditional on owner) + COMPLETED + outbox event |
| Outbox publish | claim (lease) → commit → HTTP send → mark delivered (separate tx) |

## Concurrency requirements

- Seat holds use atomic conditional `UPDATE … WHERE status='FREE'` and check the affected row count.
- Multi-seat holds lock seats in ascending `seat_id` order, with all-or-nothing rollback.
- `SET LOCAL lock_timeout` bounds waits. Deadlocks (`40P01`) get bounded retries with jitter.
- Reservation transitions are conditional on the current status (`WHERE status IN (...)`).
- Seat release and confirmation are conditional on `reservation_id = :owner`.
- Background jobs claim work with `FOR UPDATE SKIP LOCKED` plus leases, so multiple instances are safe.
- JVM locks (`synchronized`, `ReentrantLock`) are **never** used for cross-request correctness.

## Resilience requirements

- All provider calls go through `PaymentProviderClient`. Decorator order:
  `Retry(CircuitBreaker(RateLimiter(Bulkhead(http call with per-attempt timeout))))`, plus an overall deadline.
- Retry only transient errors, classified by `ProviderErrorClassifier`. Never retry declines or 4xx.
- All thresholds live in `application.yml` and can be overridden with environment variables. No magic numbers in code.

## Security requirements

- Validate all input (Bean Validation) and keep everything parameterized.
- Check reservation ownership: a user may only read or cancel their own reservations.
- Webhooks are HMAC-SHA256 signed with a timestamp. Reject invalid or stale signatures.
- Secrets come only from environment variables. `.env` is git-ignored and `.env.example` holds placeholders.
- The mock provider admin endpoints exist only under profile `dev-failure-injection`.

## Testing expectations

- New behavior needs a test that **fails without the change**.
- Concurrency claims need a concurrency test (`ExecutorService` + `CountDownLatch`, real PostgreSQL).
- Failure handling needs a WireMock or fault-injection test.
- Don't mock the database in tests of locking or transactions. Use Testcontainers.

## Documentation requirements

Update the relevant `docs/*.md` and diagrams in the same change as the code. New architectural choices need an ADR.

## Definition of done

- [ ] `./mvnw clean verify` passes locally (actually run)
- [ ] Tests cover the happy path, failure paths and concurrency where relevant
- [ ] Docs and diagrams match the code
- [ ] No secrets, no sensitive data in logs
- [ ] `docs/IMPLEMENTATION_PLAN.md` updated, including unresolved issues
