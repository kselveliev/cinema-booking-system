# ADR-0009: JdbcClient for reservation persistence, JPA elsewhere

- **Status:** Accepted, 2026-12-20

## Context

reservation-service's correctness rests on specific SQL: conditional updates with row-count checks, `SET LOCAL
lock_timeout`, `FOR UPDATE SKIP LOCKED` claims with leases, `ON CONFLICT DO NOTHING`, deterministic lock ordering.
JPA/Hibernate hides statement timing (flush on commit), batches or reorders writes, and makes "UPDATE … WHERE
status = 'FREE' returning row count" awkward. The other services do simple CRUD and queries.

## Decision

- reservation-service uses Spring's `JdbcClient` with explicit, reviewable SQL and named parameters.
- movie-search-service and notification-service use Spring Data JPA (with native queries where locking matters).
- The mock provider mixes JPA (entity) and JdbcClient (idempotency and webhook outbox).

## Consequences

- Every lock and statement in the critical path is visible in code review and in `pg_stat_activity`.
- More hand-written mapping code in reservation-service.
- A lesson recorded in the mock provider: mixing JPA and JDBC in one transaction needs an explicit
  `saveAndFlush` before JDBC statements that depend on the entity row (FK). Found by `ProviderIT`.
