# ADR-0003: Seat locking with atomic conditional UPDATE

- **Status:** Accepted, 2026-12-20

## Context

Popular screenings receive bursts of concurrent requests for the same seats. A seat must never be sold twice. Options
considered:

| Option | Problem |
|---|---|
| Read-then-write in the application | Race window between read and write |
| `SELECT … FOR UPDATE`, then UPDATE | Correct, but two round trips per seat while holding locks |
| Optimistic locking (version check + retry) | Under a hot-seat burst, N losers re-read and retry: retry storms |
| `SERIALIZABLE` isolation | Correct, but contention becomes serialization failures that need retry loops |
| Redis or distributed lock | Second source of truth; safety depends on lease timing vs GC pauses; a new failure domain |
| Seat lock table with unique constraint | Works, but duplicates state that `screening_seat.status` already models |

## Decision

A single conditional statement per seat, in one short transaction:

```sql
UPDATE screening_seat SET status='HELD', reservation_id=:r, held_until=:t
WHERE screening_id=:s AND seat_id=:seat AND status='FREE'
```

checking the affected row count. Seats are locked in ascending id order. Any miss rolls back the whole request. The
transaction uses `SET LOCAL lock_timeout = 2s` (55P03 becomes 409), with bounded retry on deadlock (40P01). Defense in depth:
`CHECK` constraint on seat state and owner, and a partial unique index on confirmed reservation seats.

## Consequences

- Correct under READ COMMITTED (PostgreSQL re-evaluates `WHERE` after a lock wait). Losers get an answer in one round
  trip. Verified: 100-thread race gives exactly one winner (`SeatConcurrencyIT`); k6 200-user bursts never double-sold.
- Throughput on a single hot screening is bounded by row-lock hand-off and pool size. Extreme bursts are shed with 503
  ([LOAD_TESTING.md](../LOAD_TESTING.md)). Production lever: a virtual waiting room per screening, not a different lock.
