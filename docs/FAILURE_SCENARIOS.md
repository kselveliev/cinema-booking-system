# Failure Scenarios

How the system behaves when each dependency fails, and how to reproduce it. "Test" names are integration tests in
`services/<service>/src/test/java/` (reservation-service keeps them in the `it` package). "Demo" scripts run against `docker compose up`.

The mock provider's failure modes (`POST /admin/failure-mode`) exist **only** under the `dev-failure-injection`
profile with `provider.admin.enabled=true` ([ADR-0006](adr/0006-payment-unknown-and-reconciliation.md),
`ProductionProfileIT`).

## Payment provider

### Card declined
- **Behavior:** 402, so no retry. Seats are released, the reservation is `FAILED` and the payment is `DECLINED`.
- **Reproduce:** book with `"paymentToken": "tok_decline"`, or failure mode `DECLINE_ALL`.
- **Test:** `PaymentResilienceIT.declinedPaymentFailsTheReservationReleasesSeatsAndIsNotRetried`.

### Transient errors (500 / 503 / 429)
- **Behavior:** up to 3 attempts with jittered exponential backoff and the **same idempotency key**. Success on a retry means one charge.
- **Reproduce:** failure mode `HTTP_503` or `RANDOM_TRANSIENT` with `probability`.
- **Test:** `PaymentResilienceIT.transientErrorIsRetriedWithTheSameIdempotencyKey`.

### Provider outage (circuit breaker)
- **Behavior:** failures open the breaker. New bookings get `503 payments-unavailable` with `Retry-After: 15`
  **before seats are held**. Reads are unaffected. After 15 s the breaker goes half-open, 3 probes succeed, and it closes.
  Held reservations waiting on a `NotAttempted` call are re-driven by the recovery job.
- **Reproduce:** `./scripts/demo-circuit-breaker.sh` (mode `HTTP_503`); watch the Grafana panel "Payment circuit breaker state".
- **Test:** `PaymentResilienceIT.circuitBreakerOpensFailsFastAndRecoversThroughHalfOpen`,
  `FailureRecoveryIT.providerOutageKeepsPaymentsUnknownThenRecoveryCompletesThem`.
- **Alert:** `PaymentCircuitOpen`.

### Payment timeout / lost response
- **Behavior:** the provider charged, but the response never arrived. The reservation goes to `PAYMENT_UNKNOWN` (seats stay
  held). The reconciler or a webhook finds `AUTHORIZED`, and the booking completes with **exactly one** charge.
- **Reproduce:** `./scripts/demo-reconciliation.sh` (mode `LOST_RESPONSE`, which also delays webhooks by 60 s so
  reconciliation is visible). Mode `TIMEOUT` (slow beyond the 2 s read timeout) behaves the same way.
- **Test:** `PaymentResilienceIT.timeoutIsTreatedAsUnknownAndResolvedByReconciliationWithoutDoubleCharging`,
  `ProviderIT.lostResponseModeChargesButFailsTheResponse`.
- **Alert:** `ReservationsStuckInPaymentUnknown` (> 10 min).

### Connection reset, nothing charged
- **Behavior:** `PAYMENT_UNKNOWN`. The status lookup returns 404, so the reservation goes back to `SEATS_HELD` and authorize is retried with the same key.
- **Test:** `PaymentResilienceIT.connectionResetThenProviderHasNoRecordRetriesAuthorizationSafely`.

### Slow provider
- **Behavior:** calls over 1.5 s count as slow. Sustained slowness (≥ 80% of calls in 10 s) opens the breaker. The bulkhead
  caps concurrent calls at 25, so a slow provider can't consume every thread.
- **Reproduce:** mode `SLOW` with `delayMs`.
- **Test:** `PaymentResilienceIT.bulkheadCapsConcurrentProviderCalls…`.

### Delayed confirmation
- **Behavior:** authorize returns `PENDING` (202), so the reservation goes to `PAYMENT_UNKNOWN` ("awaiting provider
  confirmation"). When the provider confirms, its `payment.authorized` webhook moves it to `PAYMENT_AUTHORIZED` and the saga
  captures and completes.
- **Reproduce:** mode `DELAYED_CONFIRMATION` with `delayMs: 3000`.
- **Verified live (2026-12-20):** `PAYMENT_PENDING → PAYMENT_UNKNOWN → PAYMENT_AUTHORIZED (webhook) → PAYMENT_CAPTURED → COMPLETED`.

### Duplicate / out-of-order webhooks
- **Behavior:** duplicates are recognized by event id (`processed_webhook`, same transaction). A stale `authorized` arriving
  after `captured` is ignored, because payment transitions are monotonic.
- **Reproduce:** modes `DUPLICATE_WEBHOOKS`, `OUT_OF_ORDER_WEBHOOKS`.
- **Test:** `WebhookIT.duplicateWebhookIsProcessedOnce`, `WebhookIT.outOfOrderWebhooksNeverMovePaymentBackwards`.

### Forged webhook
- **Behavior:** an invalid HMAC or a timestamp older than 5 min gets **401** and changes no state.
- **Test:** `WebhookIT.invalidSignatureIsRejected`.

### Refund failure
- **Behavior:** `REFUND_PENDING` stays queued. The reconciler retries with exponential backoff and the same key. After repeated
  failures, `booking.reconciliation.stuck` rises and alert `ReconciliationStuck` fires.
- **Reproduce:** mode `REFUND_FAILURE`, then cancel a completed booking.
- **Test:** `FailureRecoveryIT.failedRefundIsRetriedWithBackoffUntilItSucceeds`.

## Reservation service

### Crash mid-saga
See [SAGA_AND_COMPENSATION.md § Crash recovery](SAGA_AND_COMPENSATION.md#crash-recovery).
- **Reproduce:** provider mode `SLOW` (1.5 s), book, `docker compose kill reservation-service` 0.5 s later, then
  `docker compose up -d reservation-service`.
- **Verified live (2026-12-20):** left as `PAYMENT_PENDING / AUTH_PENDING`. The provider had authorized and kept retrying
  its webhook while the service was down. After the restart the webhook was applied, and the saga captured and completed
  4 s later. The provider holds exactly **1** payment (`CAPTURED`) for the reservation. Without the webhook, the
  `SagaRecoveryJob` path (stale in-flight → `UNKNOWN` → reconcile) is covered by
  `FailureRecoveryIT.instanceCrashMidAuthorizationIsRecoveredFromProviderTruth`.

### Hot seat (contention)
- **Behavior:** exactly one winner, everyone else gets 409. Under extreme bursts the DB pool saturates and requests
  are shed with **503 + Retry-After**, never 500, never a double booking.
- **Reproduce:** `./scripts/demo-concurrency.sh` (100 users, 1 seat), `./scripts/run-load-test.sh booking-contention`.
- **Test:** `SeatConcurrencyIT`; [LOAD_TESTING.md](LOAD_TESTING.md).

### Hold expiry
- **Behavior:** `HoldExpiryJob` (every 5 s) releases holds whose `held_until` (DB clock) has passed. It is conditional on
  status and ownership, so it races safely with payment confirmation.

## Notification path

### Notification service down
- **Behavior:** the booking completes regardless (the outbox decouples it). The outbox retries with backoff, and after
  10 attempts the event is `DEAD`, raising alert `OutboxDeadLetters`. Fix the service, then `POST /api/v1/admin/outbox/replay-dead`.
- **Reproduce:** `docker compose stop notification-service`, book, then check `GET /api/v1/admin/outbox?status=PENDING`.
- **Test:** `OutboxIT.notificationOutageDeadLettersTheEventAndReplayDeliversIt`.

### Email provider failing
- **Behavior:** retries with backoff (1, 2, 4, 8 s …), then `FAILED`, then replay.
- **Reproduce:** `./scripts/demo-notification-failure.sh`.
- **Test:** `NotificationIT.failingEmailIsRetriedThenDeadLetteredThenReplayed`.

### Duplicate event delivery
- **Behavior:** `processed_event` dedupes by event id. The second delivery returns `200 duplicate` and no second email is sent.
- **Test:** `NotificationIT.duplicateDeliveryOfTheSameEventCreatesOneNotification`.

## Read path

### Redis down
- **Behavior:** the Redis circuit breaker opens and reads go to PostgreSQL behind a bulkhead (503 when saturated). Readiness
  does **not** include Redis, so instances stay in rotation.
- **Reproduce:** `docker compose stop redis`, then `curl localhost:8080/api/v1/movies?name=the`. The gateway's rate limiter
  fails open.
- **Verified live (2026-12-20):** searches and a new booking succeeded through the gateway with Redis stopped; readiness
  stayed `UP`. **Cost:** the first requests took 1.5–2.3 s, then about 0.3–0.4 s each, because the gateway still attempts
  Redis for every rate-limit check before failing open. Known limitation: a circuit breaker around the rate limiter
  would remove that per-request penalty.
- **Test:** `MovieSearchIT.searchKeepsWorkingWhenRedisIsDown`.

### Reservation service down (seat map)
- **Behavior:** a stale snapshot (up to 10 min old) is served with `stale: true`. With no snapshot, `503 + Retry-After: 2`.
- **Test:** `MovieSearchIT.availabilityServesStaleSnapshot…`, `MovieSearchIT.availabilityReturns503…`.

## Database

### PostgreSQL down
- **Behavior:** readiness fails (the `db` health group), writes fail fast (2 s connection timeout), and nothing is corrupted.
  Background jobs resume on recovery because their work is persisted. There is no HA in this setup; see the limitations in
  [SYSTEM_DESIGN.md](SYSTEM_DESIGN.md#12-known-limitations).

## Invariant check

After any experiment: `./scripts/check-invariants.sh`. It verifies no seat is confirmed twice, every BOOKED seat belongs
to a COMPLETED reservation, every COMPLETED reservation has a CAPTURED payment, and every provider capture belongs to a
COMPLETED reservation (cross-database check).
