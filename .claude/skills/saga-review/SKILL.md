---
name: saga-review
description: Review the booking saga, reservation and payment state machines, compensation logic, reconciliation and webhook handling for correctness under crashes, duplicates, reordering and timeouts. Use when changing BookingSaga, PaymentReconciler, webhook handling or ReservationStatus/PaymentStatus transitions.
allowed-tools: Read Grep Glob
---

# Saga review

## Instructions
1. Read `docs/SAGA_AND_COMPENSATION.md`, `ReservationStatus`, `PaymentStatus` and the saga classes.
2. Build the step table: for each step, the local transaction, the remote call, the success transition, the
   failure transition, and the compensation.
3. For each step, analyze a **crash** at each of these points: before the remote call, after the remote call but
   before the result is persisted, and after it is persisted. Who resumes, and how (recovery job, reconciler,
   webhook)? Is resuming idempotent?
4. Analyze **duplicates** (same webhook twice, same request twice) and **reordering** (captured before
   authorized). State transitions must be monotonic and idempotent.
5. Analyze **races** between the expiry job, the orchestrator, the reconciler, webhooks and user cancel.
6. Confirm that no path reaches COMPLETED without CAPTURED payment *and* a conditional seat confirmation.
7. Confirm that every path where money was taken but no seat is delivered ends with a refund or void.

## Review criteria
- Invalid transitions are rejected (exception and no write).
- Every transition is persisted with a reason in `reservation_transition`.
- Payment timeouts lead to PAYMENT_UNKNOWN, never to FAILED.

## Expected output
A step table, a crash/duplicate/race matrix with outcomes, a list of gaps with fixes, and the tests needed to cover them.
