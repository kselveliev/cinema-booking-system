# Concurrency and Locking

The single most important property of the system: **a seat is sold at most once**, under any interleaving of
requests, background jobs, retries, webhooks and crashes.

## 1. Where the truth lives

`reservation_db.screening_seat` is the only source of truth for seat state. Redis, the search service's seat-map
cache and the client are all advisory. A seat that looks free in a 2 s old cached seat map may be taken. The
hold request then gets an honest `409`.

## 2. The seat hold: atomic conditional UPDATE

```sql
UPDATE screening_seat
SET status = 'HELD', reservation_id = :reservationId, held_until = :heldUntil, version = version + 1, updated_at = now()
WHERE screening_id = :screeningId AND seat_id = :seatId AND status = 'FREE'
```

The code checks the affected row count (`SeatInventoryRepository.holdSeat`). `1` means this request owns the seat; `0` means
someone else does.

**Why it is correct under READ COMMITTED:** when two transactions update the same row, the second blocks on the
first's row lock. After the first commits, PostgreSQL re-evaluates the second's `WHERE` clause against the **new** row
version (EvalPlanQual). `status = 'FREE'` is now false, so it updates 0 rows. It is a compare-and-set executed by
the database, with no read-then-write race window.

### The whole hold transaction (`BookingService.holdSeatsTx`)

1. `SET LOCAL lock_timeout = '2000ms'`. This bounds how long a request waits behind a contended row.
2. Insert `idempotency_record` (`ON CONFLICT DO NOTHING`). If it already exists, replay the stored reservation (or 422 on a different body).
3. One query checks preconditions: the screening exists and hasn't started (DB clock), and the user exists.
4. Validate that every seat exists for this screening, in one currency.
5. Insert the reservation (`PENDING`) and get `held_until` computed from the **database** clock.
6. Conditionally hold each seat **in ascending seat-id order**. Any `0` throws `SeatUnavailableException`, which
   **rolls back the entire transaction**: all or nothing, no partial holds.
7. Snapshot seats and prices, set the total, transition to `SEATS_HELD`, and insert the `payment` row.
8. Commit. No network I/O happened inside.

### Errors

| Situation | SQLSTATE | Response |
|---|---|---|
| Seat already held or booked | n/a (0 rows) | `409 seat-unavailable` |
| Waited longer than `lock_timeout` | `55P03` | `409 seat-contended` (retryable) |
| Deadlock | `40P01` | bounded retry (3) with jitter, then 409 |
| Connection pool exhausted | n/a (Hikari timeout) | `503 overloaded` + `Retry-After: 1` |

## 3. Deadlock avoidance

Two multi-seat requests `{A, B}` and `{B, A}` would deadlock if each locked in request order. Seats are sorted by id
before locking, so every transaction acquires locks in the same global order and no cycle can form. Every code path
that locks both a reservation and its payment does so **reservation row first, then payment row**
(`PaymentOutcomeApplier`). The 40P01 retry exists as a safety net. `SeatConcurrencyIT` runs repeated overlapping
multi-seat races, and the deadlock counter stayed at 0.

## 4. Races with background work

| Race | Resolution |
|---|---|
| Hold expiry vs payment capture | Both paths lock the reservation row (`FOR UPDATE`) and transition conditionally. Whoever commits first wins. If expiry wins, the late capture becomes `REFUND_PENDING` (compensation). Tested 5× in `SeatConcurrencyIT` (expiry vs capture). |
| Confirm vs expiry on the seat | Confirm is `UPDATE … SET status='BOOKED' WHERE reservation_id = :owner AND status = 'HELD'`, conditional on ownership. If the expiry job released the seat first, confirm updates fewer rows, and the saga refunds instead of completing. |
| Release of seats | `UPDATE … SET status='FREE' WHERE reservation_id = :owner AND status = 'HELD'`. A job can never free a seat it doesn't own. |
| Two job instances | Jobs claim with `FOR UPDATE SKIP LOCKED` plus a lease column (`next_action_at`, `next_reconcile_at`, `lease_until`). Instances partition work without coordination. |
| Webhook vs saga response | Both feed `PaymentOutcomeApplier`, which locks the rows and applies monotonic transitions. The second fact is a no-op. |

## 5. Time

All hold-expiry comparisons use the **database clock** (`now()`), never the JVM clock. Instances with skewed clocks
therefore cannot disagree about whether a hold expired. Saga steps check that the hold is still valid for the
step's maximum duration (`authorize-margin`, `capture-margin` of 20 s ≥ the 8 s operation deadline) before starting a remote call.
They never start a payment that could outlive the hold.

## 6. What is deliberately NOT used

- **JVM locks** (`synchronized`, `ReentrantLock`): useless across instances. Never used for request correctness.
- **Redis distributed locks for seats**: an extra failure domain whose safety depends on timing assumptions
  (lease expiry vs GC pauses). Redis is used for a cache-stampede lock only, where a lost lock costs one extra DB query.
- **SERIALIZABLE isolation**: correct, but turns contention into serialization failures that need retry loops. The
  conditional update gives the same guarantee for this access pattern with a single statement.
- **Optimistic locking with version retry for holds**: under a hot-seat burst, N losers would re-read and retry.
  The conditional update answers each loser in one round trip. (The `version` column exists for auditing and
  future optimistic updates of seat metadata.)
- **Holding a transaction across the payment call**: rule 2 in [CLAUDE.md](../CLAUDE.md). The saga is claim, call, apply.

## 7. Evidence

| Test / run | Result |
|---|---|
| `SeatConcurrencyIT`: 100 threads, one seat, real PostgreSQL | exactly 1 × 202, 99 × 409, 1 BOOKED seat, 1 payment, 1 authorize call |
| `SeatConcurrencyIT`: overlapping multi-seat requests ×3 | no partial holds, no double booking, 0 deadlocks |
| `SeatConcurrencyIT`: expiry vs capture ×5 | always consistent: COMPLETED with BOOKED seats, or EXPIRED with refund |
| `scripts/demo-concurrency.sh` on the live stack through the gateway | `1 × 202, 99 × 409` |
| k6 `booking-contention` (200 users, 20 seats), 7 runs | never more than one winner per seat; invariants OK after every run. Not every run sold all 20 seats: see [LOAD_TESTING.md](LOAD_TESTING.md) for the runs that shed load |
| `scripts/check-invariants.sh` after every load run | all checks OK |
