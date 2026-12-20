# Capacity Estimation

> **These are hypothetical design targets, not measured production guarantees.**
> Measured local numbers live in [LOAD_TESTING.md](LOAD_TESTING.md) and are labelled as laptop measurements.

## 1. Input assumptions

| Assumption | Value |
|---|---|
| Cinemas | 50 |
| Daily active users (DAU) | 50,000 |
| Read requests / day | 500,000 |
| Reservations / day | 10,000 |
| Peak multiplier | ×10 |
| Search latency target | p95 < 200 ms |
| Reservation initiation latency target | p95 < 500 ms (payment is asynchronous) |
| Availability target | 99.9 % (≈ 43 min downtime / 30 days) |

One day = 86,400 s.

## 2. Request rates

### Reads

```
average read RPS = 500,000 / 86,400 ≈ 5.8 RPS
peak read RPS    = 5.8 × 10        ≈ 58 RPS
```

### Writes

A reservation is not one write. One successful booking produces roughly:

| Step | DB write transactions |
|---|---|
| Hold seats + reservation + payment row + idempotency record | 1 |
| Claim payment (SEATS_HELD → PAYMENT_PENDING) | 1 |
| Record authorization | 1 |
| Claim capture | 1 |
| Record capture | 1 |
| Confirm seats + COMPLETED + outbox event | 1 |
| Outbox claim + mark delivered | 2 |
| Notification insert + send status | 2 |
| **Total** | **≈ 10** |

```
average reservation RPS = 10,000 / 86,400 ≈ 0.12 RPS
peak reservation RPS    = 0.12 × 10      ≈ 1.2 RPS
average write TPS       ≈ 0.12 × 10      ≈ 1.2 TPS
peak write TPS          ≈ 1.2 × 10       ≈ 12 TPS
```

A single PostgreSQL instance on modest hardware handles **thousands** of short write transactions per second.
At ~12 TPS peak we use well under 1 % of that capacity.

### The real peak: hot screenings

The ×10 multiplier hides the important case. When a blockbuster's tickets go on sale, thousands of users
target **one screening** in the same minute.

```
2,000 users in 60 s on one screening ≈ 33 reservation RPS on ~150 rows
```

The problem is **row contention**, not throughput. That is why the seat inventory design is the
center of this project (see [CONCURRENCY_AND_LOCKING.md](CONCURRENCY_AND_LOCKING.md)).

## 3. Storage

Approximate row sizes, including tuple header and index overhead (×2 rule of thumb):

| Table | Rows per reservation | Bytes/row (with indexes) | Bytes per reservation |
|---|---|---|---|
| reservation | 1 | 600 | 600 |
| reservation_seat (avg 2.5 seats) | 2.5 | 250 | 625 |
| reservation_transition | 6 | 200 | 1,200 |
| payment | 1 | 500 | 500 |
| payment_attempt | 3 | 300 | 900 |
| idempotency_record | 1 | 300 | 300 |
| outbox_event (jsonb) | 1 | 1,500 | 1,500 |
| notification (other DB) | 1 | 1,500 | 1,500 |
| **Total** | | | **≈ 7 KB** |

```
per day  = 10,000 × 7 KB ≈ 70 MB
per year ≈ 26 GB
```

Seat inventory (`screening_seat`):

```
50 cinemas × 8 halls × 150 seats × 5 screenings/day = 300,000 rows/day
300,000 × ~200 B (incl. indexes)                     ≈ 60 MB/day ≈ 22 GB/year
```

The catalog (movies, cinemas, screenings) is small: a few hundred MB.

**Total: < 50 GB/year.** This fits on one PostgreSQL volume. Retention policy:
- `idempotency_record` older than 24 h is deleted.
- Delivered `outbox_event` and `processed_event` rows older than 7 days are deleted.
- Past screenings' `screening_seat` rows are archived (partition by month in a real deployment).

## 4. Database connections

Little's Law: `L = λ × W` (concurrent requests = arrival rate × time in system).

| Workload | λ (peak) | W (DB time) | L (concurrent connections) |
|---|---|---|---|
| Search reads (assume 30 % cache miss) | 58 × 0.3 ≈ 17 /s | 5 ms | 0.09 |
| Availability reads (2 s cache) | ~20 /s | 5 ms | 0.1 |
| Write transactions | 12 /s | 10 ms | 0.12 |
| Hot-screening holds (lock wait included) | 33 /s | 30 ms | 1 |

Even the hot-screening case needs **about 1–2 active connections**. We configure:

- HikariCP `maximumPoolSize = 10` per service instance. The HikariCP rule of thumb is `cores × 2 + spindles`,
  and one connection per in-flight request is wasteful when requests are not DB-bound.
- 4 DB-owning services × 2 instances × 10 = **80 connections** < PostgreSQL `max_connections = 200`.

The rule that keeps this true is: **no transaction spans a network call**. One 10 s payment timeout inside a
transaction would pin a connection for 10 s and turn L = 0.12 into L = 12 per instance.

## 5. Concurrent payment requests (Little's Law)

Each booking makes two provider calls (authorize and capture).

```
healthy:  λ = 1.2 res/s × 2 calls = 2.4 calls/s,  W = 0.5 s  →  L ≈ 1.2 concurrent calls
slow:     W = 3 s (per-attempt timeout)                     →  L ≈ 7.2
degraded: W = 3 s × 3 attempts + backoff ≈ 10 s             →  L ≈ 24
```

A **bulkhead of 25 concurrent provider calls** covers the degraded case at peak. Anything beyond it is rejected
immediately and retried later by the recovery job, instead of exhausting threads.
The circuit breaker stops the degraded state from lasting: once it opens, L drops to ≈ 0.

## 6. Cache sizing (Redis)

| Data | Items | Size each | Total |
|---|---|---|---|
| Movies | 10,000 | 2 KB | 20 MB |
| Search result pages | 20,000 hot keys | 4 KB | 80 MB |
| Screenings (50 cinemas × 40/day × 14 days) | 28,000 | 1 KB | 28 MB |
| Seat availability (active screenings, 2 s TTL) | 2,000 | 4 KB | 8 MB |
| Rate-limiter buckets | 50,000 users | 100 B | 5 MB |
| **Total** | | | **≈ 150 MB** |

One Redis instance with `maxmemory 256mb` and `allkeys-lru` is enough. Redis is a **performance** component only.
Booking correctness never depends on it.

## 7. Expected bottlenecks (in order)

1. **Hot-row contention** on popular screenings. Mitigated by short transactions, deterministic lock order,
   `lock_timeout`, and immediate 409 responses.
2. **Payment provider latency and outages.** Mitigated by asynchronous payment, timeouts, the bulkhead and the circuit breaker.
3. **Cache stampede** when a hot key expires, or a full DB fallback when Redis is down. Mitigated by a per-key lock,
   TTL jitter, and a DB-fallback bulkhead (load shedding).
4. **Connection pool exhaustion** if someone adds a network call inside a transaction. Mitigated by architecture
   rules in `CLAUDE.md` and code review skills.
5. **Outbox backlog** if the notification service is down. This is harmless to bookings and visible on a metric and alert.

## 8. Why PostgreSQL is sufficient and sharding is unnecessary

- Peak write load is roughly **12 TPS**; a single PostgreSQL primary comfortably serves thousands.
- Total data is **< 50 GB/year**, and the working set (upcoming screenings) is a few hundred MB and fits in RAM.
- The core invariant is "one seat, one booking." That is a **single-row** atomic operation, which a single primary
  makes trivially strong. Sharding would add cross-shard coordination for multi-seat holds, rebalancing, and
  operational burden, all for zero benefit at this scale.
- When growth is needed, the scaling path is: read replicas for search → partitioning `screening_seat` by date →
  splitting databases per service onto separate instances (already logically separated) → only then
  sharding by `cinema_id`. A natural shard key exists, because a screening never spans cinemas.

See [ADR-0008](adr/0008-no-kafka-kubernetes-sharding.md).
