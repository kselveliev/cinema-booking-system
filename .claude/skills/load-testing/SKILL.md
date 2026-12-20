---
name: load-testing
description: Create, run and interpret k6 load tests for the cinema booking system (search, availability, reservations, peak, hot-seat contention, payment degradation) and record measured results honestly. Use when asked to load test, benchmark or capacity-check the system.
---

# Load testing

## Instructions
1. Check the stack is up: `docker compose ps` (all services healthy).
2. Scenarios live in `load-tests/*.js`. Run them via Docker (k6 is not required on the host):
   ```bash
   ./scripts/run-load-test.sh search          # or availability, reservations, peak, hot-screening, payment-degradation
   ```
3. Collect for each run: throughput (req/s), p50/p95/p99 latency, error rate per status code, and
   domain metrics from Prometheus (holds, 409 conflicts, breaker state, bulkhead rejections).
4. Interpret against `docs/CAPACITY_ESTIMATION.md` targets: search p95 < 200 ms, reservation initiation p95 < 500 ms.
   For hot-screening, a high 409 rate is **expected and correct**. The success criterion is zero double bookings
   (`scripts/check-invariants.sh`).
5. Record results in `docs/LOAD_TESTING.md` with the date, hardware (`sysctl -n machdep.cpu.brand_string`,
   Docker resources), the commit SHA and the raw k6 summary.

## Rules
- **Never invent or extrapolate numbers.** If a scenario wasn't run, write "not executed".
- Always label laptop results as non-representative of production.

## Expected output
An updated `docs/LOAD_TESTING.md` section per scenario: command, environment, k6 summary table,
invariant check result and a short interpretation.
