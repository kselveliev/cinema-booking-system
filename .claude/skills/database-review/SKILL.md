---
name: database-review
description: Review Flyway migrations, JPA entities and SQL queries for schema correctness, constraints, indexes, query plans, migration safety and service data ownership. Use when adding or changing a migration, entity or repository query.
allowed-tools: Read Grep Glob
---

# Database review

## Instructions
1. Read the new or changed migration(s) and the entities and repositories that use them.
2. Check:
   - Primary keys and foreign keys (only **within** one service's database).
   - Unique constraints that encode business invariants (e.g. `(screening_id, seat_id)`, idempotency keys).
   - `CHECK` constraints for status columns and state invariants.
   - An index for every query predicate on a hot path. Partial indexes for status-filtered job queues.
   - `NOT NULL` used deliberately, `timestamptz` for instants, money in `bigint` minor units.
   - Migration safety: never edit an applied migration; avoid table-rewriting operations on large tables.
3. For each new query, reason about the plan (index usage, row estimates) and its locking behavior.
4. Confirm that no query touches another service's database.

## Review criteria
- All SQL is parameterized.
- Conditional updates include the expected-state predicate.
- Queue-like tables have a partial index matching the claim query.

## Expected output
Findings grouped by migration, entity and query, each with severity and the suggested DDL or SQL fix.
