---
name: concurrency-review
description: Review code touching seat inventory, reservation state transitions, background job claiming or any shared mutable state for race conditions, lost updates, deadlocks and double booking. Use for any change under reservation-service inventory, reservation, payment or outbox packages.
allowed-tools: Read Grep Glob
---

# Concurrency review

## Instructions
For every write path changed, answer these questions explicitly:

1. **What is the invariant?** For example: "a seat is BOOKED by at most one reservation".
2. **What enforces it?** Acceptable answers: a conditional `UPDATE … WHERE <expected state>` with a checked
   row count, a unique constraint, or `SELECT … FOR UPDATE` in a short transaction. **Not acceptable**:
   `synchronized`, an in-memory cache, a Redis lock alone, or check-then-act across two transactions.
3. **What if two instances run this at the same time?** Walk through an interleaving.
4. **Lock ordering**: are multiple rows locked in a deterministic order (ascending `seat_id`)?
5. **Lock duration**: is any network call or sleep made while holding a lock or an open transaction?
6. **Isolation level**: does correctness rely on behavior specific to READ COMMITTED (re-evaluation of the
   WHERE clause after a blocking update)? Is that documented?
7. **Background jobs**: do they use `FOR UPDATE SKIP LOCKED` and leases, and are they safe after a crash mid-batch?
8. **Ownership**: are release and confirm conditional on `reservation_id = :owner`?

## Review criteria
- Every conditional update checks its affected-row count.
- Bounded retries on deadlock or serialization failure (SQLSTATE `40P01` / `40001`) only.
- A concurrency test exists (N threads, real PostgreSQL) for each new contention point.

## Expected output
A table of write paths × (invariant, enforcement, interleaving analysis, verdict), followed by findings
and the concurrency tests that should be added.
