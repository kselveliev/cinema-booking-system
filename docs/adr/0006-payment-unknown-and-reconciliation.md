# ADR-0006: PAYMENT_UNKNOWN and reconciliation for ambiguous outcomes

- **Status:** Accepted, 2026-12-20

## Context

A timeout or connection reset after a request was sent says nothing about whether the provider charged the card.
Treating it as a failure releases the seats while the customer may have paid. Treating it as success sells tickets that
were never paid for.

## Decision

- Every provider operation uses a deterministic idempotency key (`{reservationId}:auth|capture|void|refund`), and
  the provider allows one payment per merchant reference (the reservation id).
- `ProviderErrorClassifier` distinguishes "definitely not processed" (connect refused, 429, breaker open) from
  "possibly processed" (read timeout, reset, 5xx).
- Possibly processed and retries exhausted: reservation `PAYMENT_UNKNOWN`, payment `UNKNOWN`. **Seats stay held.**
- Resolution comes from whichever arrives first: a signed webhook, or `PaymentReconciler` querying
  `GET /v1/payments?merchantReference=` with exponential backoff and jitter. Not found: retry authorize with the same key.
- If the hold expires before resolution, seats are released, and money found later is voided or refunded.
- The mock provider's failure-injection admin API (used to demonstrate all this) exists only under the
  `dev-failure-injection` profile plus an explicit property.

## Consequences

- No lost money, no double charge: verified by `PaymentResilienceIT`, `FailureRecoveryIT`, `WebhookIT`, and live by
  `scripts/demo-reconciliation.sh` (`LOST_RESPONSE` mode: one provider payment, booking COMPLETED).
- Some bookings take longer to resolve, so the UI must show "confirming payment".
- Operational duty: `ReservationsStuckInPaymentUnknown` and `ReconciliationStuck` alerts.
