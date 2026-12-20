# Saga and Compensation

A booking spans two systems that cannot share a transaction: our database (seats, reservation) and the payment
provider (money). The booking is therefore an **orchestrated saga** ([ADR-0004](adr/0004-orchestrated-saga.md)): a
persisted state machine in `reservation_db`, driven by `BookingSaga`, with explicit compensations.

## Steps

| # | Step | Local transaction | Remote call (no transaction open) | Idempotency key |
|---|---|---|---|---|
| 1 | Hold seats | idempotency record + conditional holds + reservation `SEATS_HELD` + payment `NEW` | n/a | API `Idempotency-Key` |
| 2 | Authorize | claim: `SEATS_HELD → PAYMENT_PENDING`, payment `NEW → AUTH_PENDING` | `POST /v1/payments/authorizations` | `{id}:auth` |
| 3 | Capture | claim: payment `AUTHORIZED → CAPTURE_PENDING` | `POST /v1/payments/{pid}/capture` | `{id}:capture` |
| 4 | Confirm | seats `HELD → BOOKED` (owner-conditional) + `COMPLETED` + outbox event | n/a | n/a |

Each remote step follows **claim, call, apply**:

1. **Claim** in a short transaction: a conditional transition proves this worker owns the step and records intent
   (`AUTH_PENDING`). It also checks that the hold is valid for at least `authorize-margin` (20 s) by the **DB clock**, so a
   payment is never started that could outlive the hold.
2. **Call** with no transaction or lock held (rule 2 in [CLAUDE.md](../CLAUDE.md)).
3. **Apply** the result through `PaymentOutcomeApplier`, the single place where payment facts change state. It locks
   the reservation row, then the payment row, and applies monotonic transitions.

The saga runs on a bounded executor (`sagaExecutor`: 8–16 threads, queue 200, `AbortPolicy`). If the executor rejects
work, the reservation is simply left for `SagaRecoveryJob`. The request has already returned `202`.

## Compensations

| Failure | Detected by | Compensation | Final state | Test |
|---|---|---|---|---|
| Card declined | 402 from authorize | release seats | `FAILED`, payment `DECLINED` | `PaymentResilienceIT.declinedPayment…` |
| Capture permanently rejected | 4xx from capture | void the authorization (`{id}:void`), release seats | `FAILED`, payment `VOIDED` | `PaymentResilienceIT.permanentCaptureRejection…` |
| Hold expired before payment | `HoldExpiryJob` | release seats; payment `NEW → ABANDONED` | `EXPIRED` | `SeatConcurrencyIT.expiryRacing…` |
| Authorization discovered after expiry | reconciler or webhook | void the authorization | `EXPIRED`, payment `VOIDED` | `FailureRecoveryIT.authorizationDiscoveredAfterExpiry…` |
| Capture discovered after expiry | reconciler or webhook | refund (`{id}:refund`) | `REFUNDED` | `FailureRecoveryIT.paymentCapturedAfterHoldExpired…`, `WebhookIT.captureWebhookForExpiredReservation…` |
| Captured, but seats no longer held at confirm | confirm updates fewer rows than expected | refund | `REFUNDED` | `SeatConcurrencyIT.expiryRacing…` |
| User cancels a completed booking | API | release seats, refund, `RESERVATION_CANCELLED` event | `REFUNDED` | `ReservationApiIT.cancellingACompletedBooking…` |
| Refund fails | provider 5xx | retry with exponential backoff; alert if stuck | eventually `REFUNDED` | `FailureRecoveryIT.failedRefundIsRetried…` |

Compensations are themselves idempotent (`{id}:void`, `{id}:refund`) and resumable: `VOID_PENDING` and
`REFUND_PENDING` are queue states that the reconciler drives to completion with backoff.

## Ambiguity: `PAYMENT_UNKNOWN`

A timeout tells you nothing about whether the provider processed the request. Treating it as a failure would release
seats while the customer may have been charged, which is the worst possible outcome. So
([ADR-0006](adr/0006-payment-unknown-and-reconciliation.md)):

1. Retries with the **same key** (the provider replays the stored result if it did process the first attempt).
2. If retries exhaust and any attempt may have reached the provider: `PAYMENT_UNKNOWN`. Seats **stay held**.
3. The truth arrives from either of two independent channels, whichever comes first:
   - **Webhook** (`payment.authorized`, `payment.captured`, …), HMAC-verified and deduplicated by event id.
   - **`PaymentReconciler`**: `GET /v1/payments?merchantReference={id}`, with exponential backoff and jitter.
4. Provider says *not found*: nothing was charged. Back to `SEATS_HELD`, and authorization is retried with the same key.
5. The hold expires while unknown: the seats are released, and any money found later is voided or refunded (see the table above).

## Crash recovery

| Crash point | Left behind | Recovered by |
|---|---|---|
| After hold commit, before saga started | `SEATS_HELD`, `next_action_at` due | `SagaRecoveryJob` re-drives the step |
| During the authorize call | `PAYMENT_PENDING` / `AUTH_PENDING` older than 60 s | `SagaRecoveryJob` marks it `UNKNOWN` (the caller is presumed dead), then the reconciler resolves it from provider truth (`FailureRecoveryIT.instanceCrashMidAuthorization…`) |
| After capture, before confirm | `PAYMENT_CAPTURED` | `SagaRecoveryJob` runs confirm (`FailureRecoveryIT.capturedButNotConfirmed…`) |
| After confirm, before notification | outbox row `PENDING` | outbox relay (at least once) |
| Relay claimed an event then died | outbox row leased | lease expires, another relay delivers (`OutboxIT`) |

All jobs claim work with `FOR UPDATE SKIP LOCKED` plus a lease, so any number of instances can run them.

## Why orchestration, not choreography

The booking has one owner (reservation-service) and a strict order of steps with compensations that depend on
precise state. An explicit state machine in one table, with a transition log, answers "where is booking X and why?"
with one query (`GET /api/v1/reservations/{id}/transitions`). Choreography over a broker would spread that state
across services and add a broker to operate, for about 1 booking per second.
