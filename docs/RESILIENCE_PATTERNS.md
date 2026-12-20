# Resilience Patterns

The payment provider is the system's least reliable dependency and its most dangerous one: a mistake there costs
customers money. The read path's dependencies (Redis, the availability call) are unreliable too, but only cost
latency. The patterns below differ accordingly.

## 1. Payment provider client (`PaymentProviderClient`)

```
caller ─► overall deadline (8 s) ─► Retry ─► CircuitBreaker ─► RateLimiter ─► Bulkhead ─► HTTP (connect 1 s, read 2 s)
```

| Layer | Configuration (`application.yml`, all env-overridable) | Purpose |
|---|---|---|
| Timeouts | connect 1 s, read 2 s per attempt (JDK `HttpClient`) | No call can hang a thread |
| Overall deadline | `payment.provider.operation-deadline: 8s` | Bounds retries + waits; kept < `authorize-margin` (20 s), so a call never outlives the seat hold |
| Retry | 3 attempts, 200 ms × 2ⁿ, ±50% jitter; **`Transient` only** | Rides out blips; jitter avoids synchronized retry waves |
| CircuitBreaker | 10 s time window, ≥ 20 calls, 50% failures or 80% slow (> 1.5 s); 15 s open; 3 half-open probes | Stops hammering a failing provider; enables fail-fast at the API edge |
| RateLimiter | 50 calls/s, waits ≤ 500 ms for a permit | Respects the provider's contractual limit |
| Bulkhead | 25 concurrent calls, 100 ms wait | Caps threads and sockets tied up by a slow provider (Little's Law: [capacity §5](CAPACITY_ESTIMATION.md)) |

### Why this order

- **Bulkhead innermost**: a permit is held only for the HTTP call itself, not while waiting for a retry backoff.
- **RateLimiter inside the CircuitBreaker**: while the breaker is open, calls are rejected *before* they spend rate permits.
  Note the consequence found in load testing: time spent waiting for a permit counts as call duration for the breaker's
  slow-call metric. That's acceptable because the wait is capped at 500 ms, far below the 1.5 s slow threshold.
- **CircuitBreaker inside Retry**: every attempt is recorded by the breaker. Once it opens, the next attempt is rejected
  with `CallNotPermittedException`, which is not in `retry-exceptions`, so the retry loop stops immediately instead of
  waiting out its backoff against a dead provider.
- **Deadline outermost**: no combination of retries and waits can exceed 8 s.

### Error classification (`ProviderErrorClassifier`): the heart of payment safety

| Failure | Retried? | Could the provider have processed it? | Saga outcome if retries exhaust |
|---|---|---|---|
| connect refused / connect timeout / DNS | yes | **no** | `NotAttempted`: back to `SEATS_HELD`, retry later |
| read timeout / connection reset | yes (same key) | **yes** | `Unknown`: `PAYMENT_UNKNOWN`, reconcile |
| 5xx | yes (same key) | **yes** (conservative) | `Unknown` |
| 429 | yes | no | `NotAttempted` |
| 409 `request_in_progress` | yes | yes | `Unknown` |
| 402 decline | **never** | final | `FAILED`, seats released |
| other 4xx (e.g. `invalid_state`) | **never** | final | `Rejected`: compensation |
| breaker open / bulkhead full / rate limited | no call made | no | `NotAttempted` |

The `possiblyProcessed` flag accumulates across attempts (`AttemptTracker`). If *any* attempt may have reached the
provider, the overall outcome is `Unknown`, never `NotAttempted`, even if the last attempt was refused at connect.

**Retries are safe only because every call carries an idempotency key** derived from the reservation
(`{id}:auth`, `{id}:capture`, `{id}:void`, `{id}:refund`), stable across retries, reconciliation and instance restarts.
As a second guard, the provider allows one payment per `merchantReference` (the reservation id), even with a new key.

### Breaker states in the API

When the breaker is **open**, `POST /api/v1/reservations` answers `503 payments-unavailable` with `Retry-After: 15`
**before holding any seats**. Holding seats you cannot sell would make an outage worse for everyone. Reads keep working.
Verified by `PaymentResilienceIT.circuitBreakerOpensFailsFastAndRecoversThroughHalfOpen` and
`scripts/demo-circuit-breaker.sh`.

### Load-test lessons (details in [LOAD_TESTING.md](LOAD_TESTING.md))

1. `timeout-duration: 0` on the rate limiter turned micro-bursts into 5 s saga delays. It now waits up to 500 ms.
2. A **count-based** 20-call window spans less than a second at peak, so a single GC pause opened the breaker. A
   **time-based** 10 s window opens on sustained degradation only.
3. In small containers the JVM picks SerialGC; a 3.4 s full GC in the provider looked like a provider outage. Images use G1.

## 2. Read path (movie-search-service)

| Dependency | Pattern | Behavior when it fails |
|---|---|---|
| Redis | 250 ms command timeout + `redis` circuit breaker | Breaker opens and reads go straight to PostgreSQL; the cache is an optimization only |
| PostgreSQL on cache miss | `cacheLoader` bulkhead (20 concurrent, 50 ms wait) | Excess load gets **503 + Retry-After** instead of a pile-up on the database (load shedding) |
| Cache stampede | per-key `SET NX PX` lock (3 s), losers briefly re-read; compare-and-delete Lua unlock | One loader per hot key |
| Synchronized expiry | ±10% TTL jitter | Keys written together don't expire together |
| reservation-service (seat availability) | Retry(CircuitBreaker), 2 s fresh cache, **10 min stale snapshot** | Serves the last known seat map marked `stale: true`; 503 only if no snapshot exists |
| DB pool exhausted | exception mapped to 503 + `Retry-After: 1` | Shed, don't 500 |

Tested in `MovieSearchIT` (including stopping the real Redis container mid-test).

## 3. Gateway

- **Rate limiting:** Redis token buckets per user (or per IP when anonymous). Reads use 50/s with a burst of 100; reservation creation uses
  2/s with a burst of 5. Excess gets **429**. If Redis is down, Spring Cloud Gateway's `RedisRateLimiter` **fails open** (allows
  the request). That's the deliberate choice for a booking site: losing rate limiting briefly is better than losing all traffic.
  Downstream bulkheads and load shedding still protect the services.

## 4. Asynchronous side effects

| Mechanism | Retry policy | Terminal state | Recovery |
|---|---|---|---|
| Outbox relay → notification | exponential 1 s → 5 min, 10 attempts | `DEAD` | `POST /api/v1/admin/outbox/replay-dead` |
| Notification → email | exponential with jitter 1 s → 5 min, 5 attempts | `FAILED` | `POST /internal/admin/notifications/replay-failed` |
| Provider → webhooks | exponential up to 5 min, 8 attempts | `FAILED` | reconciler covers the gap |
| Reconciler → provider status lookups | exponential with jitter in SQL, 2 s → 5 min | alert `ReconciliationStuck` | operator |

All of them use **leases** (claim, commit, work outside the transaction, mark with an owner check), so a crash causes
redelivery, never loss, and a stale worker cannot overwrite a newer result (`OutboxIT`).

## 5. What the system does NOT do

- **No retry of non-idempotent operations.** Every retried operation is idempotent by key.
- **No hedged requests** to the payment provider (a hedge is a deliberate duplicate charge attempt).
- **No timeouts that end in "failed".** An ambiguous payment is `PAYMENT_UNKNOWN` until proven otherwise ([ADR-0006](adr/0006-payment-unknown-and-reconciliation.md)).
