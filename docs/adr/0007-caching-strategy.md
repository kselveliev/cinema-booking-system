# ADR-0007: Cache-aside for the catalog, never for inventory

- **Status:** Accepted, 2026-12-20

## Context

Reads outnumber writes by orders of magnitude (peak 58 read RPS vs 1.2 booking writes/s). Catalog data changes rarely.
Seat availability changes constantly and its truth lives in reservation-service.

## Decision

- **Catalog:** cache-aside in Redis with per-type TTLs (movies 10 m, searches 5 m, cinemas 1 h, screenings 2 m) plus ±10%
  jitter. A per-key `SET NX PX` stampede lock with compare-and-delete release. Generation-based invalidation on admin
  updates, after the database commit. A Redis circuit breaker; on Redis failure, read PostgreSQL behind a bulkhead (503 when saturated).
- **Seat map:** a 2 s cache plus a 10 min *stale* snapshot used only when reservation-service is unavailable, marked
  `stale: true`.
- **Inventory decisions are never made from a cache.** A hold is always the conditional UPDATE in PostgreSQL. A
  stale seat map can only produce an honest 409.

Rejected: read-through and write-through (coupling writes to Redis availability), and caching seat state as truth.

## Consequences

- Redis is an optimization. `MovieSearchIT` proves search works with the Redis container stopped, and readiness
  excludes Redis.
- Up to minutes of catalog staleness after a direct DB change (admin API invalidates immediately).
- Cost when Redis is down: about 300 ms per request at the gateway (rate limiter attempts Redis, then fails open).
  Recorded as a known limitation.
