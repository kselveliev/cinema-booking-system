# Load Testing

> **Every number below was measured on 2026-12-20** by the commands shown. They describe a **laptop**, not
> production: one Docker Desktop VM shared by every service, PostgreSQL, Redis, Prometheus, Grafana *and* the load
> generator. Use them to understand behavior (where it saturates, what fails first, whether correctness holds),
> not as capacity figures. The capacity model is in [CAPACITY_ESTIMATION.md](CAPACITY_ESTIMATION.md).

## Environment

| Item | Value |
|---|---|
| Host | Apple M2 (Mac14,2), 8 GB RAM, macOS |
| Docker | Docker Desktop VM: 8 vCPUs, **3.9 GiB RAM** (also running two unrelated containers from another project) |
| Stack | `docker compose up` from this repository: 5 JVM services, PostgreSQL 16, Redis 7, Prometheus, Grafana |
| Load generator | k6 1.3.0 (`grafana/k6` image) on the compose network, via `./scripts/run-load-test.sh` |
| Data | Seed data: 10 movies, 5 cinemas, 10 halls × 100 seats, 420 screenings, 1,000 users |

## Scenarios

| Script | Purpose | Shape |
|---|---|---|
| `load-tests/search-load.js` | Read path at the estimated **peak** (58 RPS) | constant arrival 60/s, 2 min; 50% search, 30% screenings by date, 20% seat map |
| `load-tests/booking-contention.js` | Correctness under a hot-screening burst | 200 users at once, 1 request each, on the **same 20 seats** |
| `load-tests/booking-throughput.js` | Write path at **10× the estimated peak** (12 bookings/s) | constant arrival 12/s, 1 min, distinct seats across 7 days of screenings; polls each booking to completion |

```bash
./scripts/run-load-test.sh search-load
./scripts/run-load-test.sh booking-contention -e DAY=8      # DAY picks a fresh screening (days ahead)
./scripts/run-load-test.sh booking-throughput
./scripts/check-invariants.sh                               # run after every booking test
```

Each run writes a k6 summary to `load-tests/results/` (git-ignored).

## Results: final configuration, warm JVMs

| Scenario | Throughput | Errors | Latency | Correctness |
|---|---|---|---|---|
| search-load | 7,202 requests, 59.8 RPS | **0.00%** | p95 **93 ms** overall: search 72 ms, screenings 86 ms, seat map 152 ms; max 1.0 s | n/a |
| booking-throughput | 720 bookings in 60 s (12/s), 2,242 HTTP requests | **0.00%** | create p50 20 ms, **p95 233 ms**; saga to COMPLETED p50 291 ms, **p95 950 ms**, max 2.1 s | 720/720 COMPLETED; invariants OK |
| booking-contention | 200 requests in about 1 s | 0 unexpected | see run log below (p50 0.75–2 s) | exactly 1 winner per seat; invariants OK |

## Full run log, including the failures

Running the load tests found **five real problems**. They are listed in the order found, with their fixes. Results from
before the fixes are kept on purpose: they are the most instructive part.

### Configuration A: JVM ergonomics (SerialGC), 400 MiB containers, count-based breaker, rate limiter `timeout-duration: 0`

| # | Run | Result |
|---|---|---|
| A1 | search-load | 7,153 req, 58.3 RPS, 0.00% errors, p95 64 ms (search 53, screenings 50, seat map 98), max 2.66 s, 49 dropped iterations |
| A2 | contention | **9 won, 1 × 409, 190 × HTTP 500**, invariants OK. Finding **F1** |
| A3–A4 | contention (same code) | 20 won / 180 × 409 / 0 unexpected; p50 4.96 s, then 1.53 s |
| A5–A7 | contention after F1 fix | 20 / 180 / 0 each time; p50 2.13 s, 2.0 s, 0.59 s (JIT warming) |
| A8 | throughput | 705 bookings, 100% accepted; 677 COMPLETED within the 10 s polling window, 26 later; create p95 659 ms; saga p50 394 ms but **p95 9.93 s**. Finding **F2** |
| A9 | throughput after F2 fix | 525 × 202 but **195 × 503** (circuit breaker OPEN); create p95 144 ms; saga p95 494 ms. Findings **F3, F4** |

### Configuration B: G1, 448 MiB containers, 10 s time-based breaker, rate limiter waits 500 ms (fresh stack, cold JVMs)

| # | Run | Result |
|---|---|---|
| B1 | search-load (cold) | 7,166 req, 58.4 RPS, **1.96% errors** (seat-map 503s from the availability fallback, plus one 500; finding **F5**), p95 106 ms, max 2.58 s |
| B2–B3 | contention | 20 / 180 / 0; p50 1.88 s, then 0.75 s |
| B4 | contention | **0 won, 200 × 503** (load shed), p50 0.50 s; invariants OK |
| B5 | throughput (cold) | 263 of 423 accepted, **160 × 503**, create p95 14.6 s, breaker opened. VM at that moment: 85 MB free, swap in use, CPU pressure (PSI some avg60) 30%, G1 young pauses up to 3.1 s |
| B6 | throughput (warm) | **720/720 COMPLETED, 0 errors**, create p95 233 ms, saga p95 950 ms |
| B7 | search-load (warm) | 7,203 req, 59.5 RPS, **0.00% errors**, p95 25 ms (search measured incorrectly, superseded by C2; see correction below) |

### Configuration C: final code (all fixes), corrected search scenario

> **Correction.** Runs A1, B1 and B7 used `GET /api/v1/movies?q=…`, but the API parameter is `name`. The service
> ignored `q`, so every "search" in those runs was the same first-page listing, one hot cache key. Their search
> latencies overstate real search performance and are superseded by C1 and C2. Found while writing
> [API_DESIGN.md](API_DESIGN.md); the scenario and `demo-booking.sh` now use `name=`.

| # | Run | Result |
|---|---|---|
| C1 | search-load, cold (immediately after rebuilding two services) | 6,618 req, 54.6 RPS, **2.34% errors (all 155 were seat-map 503s; 0 × 500, which confirms F5 under load)**, 584 dropped iterations, p95 4.83 s, max 11.5 s |
| C2 | search-load, warm | 7,202 req, 59.8 RPS, **0.00% errors**, p95 93 ms (search 72, screenings 86, seat map 152), max 1.0 s; all thresholds met |

### Findings and fixes

| ID | Symptom | Root cause | Fix | Verified by |
|---|---|---|---|---|
| F1 | 190 × **HTTP 500** in a 200-user burst | Hikari pool (10) exhausted, so `SQLTransientConnectionException` surfaced as 500. Sampling `pg_stat_activity` showed connections `idle in transaction / ClientRead` (no lock waits): about 12 round trips per hold transaction × Docker network latency × 200 queued requests | 1) Pool exhaustion and transaction timeouts mapped to **503 + `Retry-After: 1`** (load shedding; the request had no effect). 2) Three precondition queries merged into one round trip | `OverloadMappingTest`; runs A5–A7 had 0 unexpected |
| F2 | Saga completion p95 9.9 s although p50 was 0.4 s | Payment `RateLimiter` with `timeout-duration: 0` rejected 74 calls during micro-bursts at an average of 24 calls/s (limit 50/s). Each rejection is "not attempted", so the saga backs off 5 s | Wait up to 500 ms for a permit (`PAYMENT_RATE_LIMIT_WAIT`) | A9: 0 rejections, saga p95 494 ms |
| F3 | Breaker OPEN with **zero failed calls** | Opened on **slow-call rate**. A 20-call count window spans < 1 s at this load, so one stall made 80% of the window "slow" | 10 s **time-based** window, minimum 20 calls: a single stall is a small fraction; sustained degradation still opens it | B6: no breaker opening on a warm stack |
| F4 | 3.4 s stall in the mock provider | JVM ergonomics pick **SerialGC** when container memory < 1792 MB; a full GC (cause `CodeCache GC Threshold`) froze all in-flight calls | Images set `-XX:+UseG1GC -XX:MaxGCPauseMillis=100` explicitly | Pause metrics on the warm stack. Note: on the starved cold VM (B5) G1 young pauses still reached 3 s; that is resource starvation, see below |
| F5 | One seat-map **500** in the search service | Same as F1, via Hibernate (`DataAccessResourceFailureException`) | Mapped to 503 + `Retry-After` | Unit test; run C1 had 155 errors, all 503, 0 × 500 |

### What the cold runs (B1, B4, B5, C1) show

They ran right after `docker compose down -v && up`, with JIT compilation in progress, inside a VM that had 85 MB free
memory, used swap, and showed CPU pressure (PSI) averaging 30%. Under these conditions the system **shed load (503)
instead of failing (500) or corrupting data**: every invariant check passed after every run, including B4, where all 200
requests were shed. That is the intended degradation. The same configuration on warm JVMs (B6, B7) met every target.

Raising the Docker VM to 6–8 GB (as recommended in the README) is the obvious next step before trusting cold-start
numbers. It was not done for these runs.

## Invariants after every booking run

`./scripts/check-invariants.sh` returned OK for every check after every run above:

```
seats confirmed for more than one reservation                  OK
BOOKED seats whose reservation is not COMPLETED                OK
COMPLETED reservations without a CAPTURED payment              OK
HELD seats owned by a terminal reservation                     OK
more than one payment per reservation                          OK
provider: more than one non-declined payment per reference     OK
provider: CAPTURED payments without a COMPLETED reservation    OK
```

## Interpreting the numbers against the capacity model

- The read path held the **estimated peak (58 RPS) with p95 93 ms** on warm JVMs (C2), inside the 300 ms target. On cold
  JVMs in a starved VM (C1) it degraded to multi-second tails and shed seat-map requests rather than failing.
- The write path held **10× the estimated peak booking rate** with 0 errors on warm JVMs.
- A **200-user simultaneous burst on 20 seats** is about 16× what a 10-connection pool is sized for. The system queues
  for up to about 2 s and then sheds. Raising the pool would only move the queue into PostgreSQL. The right production levers are
  a gateway-side per-screening concurrency limit (a "virtual waiting room") and more reservation instances.

## Not measured

- Multi-instance deployments (each service ran as one instance).
- Long soak tests (memory leaks, idempotency table growth).
- Failure injection *during* load (provider outage at 12 bookings/s). This is covered functionally by integration tests and demo scripts, not under load.
