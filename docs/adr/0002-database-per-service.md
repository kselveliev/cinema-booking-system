# ADR-0002: Database per service on one PostgreSQL instance

- **Status:** Accepted, 2026-12-20

## Context

Shared databases couple services through schemas and let one service's queries lock another's rows. Separate database
servers per service are expensive for a laptop stack.

## Decision

One PostgreSQL 16 instance hosting four databases (`catalog_db`, `reservation_db`, `notification_db`, `payment_db`),
each owned by its own login role, with `REVOKE ALL ON DATABASE … FROM PUBLIC` and schema ownership restricted
(`infrastructure/postgres/init-databases.sh`). Each service runs its own Flyway migrations.

## Consequences

- Isolation is enforced by PostgreSQL permissions, not by convention: a service cannot connect to another's database.
- Cross-service queries are impossible by design. `scripts/check-invariants.sh` does its cross-database check in the
  shell, mirroring how production reconciliation would compare two systems.
- The shared instance is a shared failure and resource domain (CPU, connections: 4 pools × 10 = 40 of `max_connections`
  200). Splitting is a connection-string change.
- No HA in this setup: production would use a managed PostgreSQL with synchronous standby and PITR.
