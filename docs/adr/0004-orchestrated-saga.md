# ADR-0004: Orchestrated saga for booking and payment

- **Status:** Accepted, 2026-12-20

## Context

A booking spans our database and an external payment provider. 2PC is unavailable (the PSP is a third party) and
undesirable. Each step can fail, time out ambiguously, or be duplicated.

## Decision

An **orchestrated saga** owned by reservation-service: a persisted state machine (`reservation.status`,
`payment.status`), each step being *claim (short TX), then remote call (no TX), then apply (short TX)*, with explicit
compensations (release seats, void, refund) and a transition log. The HTTP request returns `202` after the seat hold;
payment proceeds asynchronously on a bounded executor; background jobs (`SagaRecoveryJob`, `PaymentReconciler`,
`HoldExpiryJob`) re-drive any step left behind by a crash.

Rejected: **choreography** over a message broker. It spreads one booking's state across services and needs a broker,
for about 1 booking/s. Also rejected: a **synchronous** payment call inside the request. That ties request threads to the
provider's latency, and a timeout would leave the client unsure of the outcome.

## Consequences

- One query answers "where is booking X and why?" (`/transitions`).
- Clients must poll (or, in production, receive a push notification).
- Correctness depends on every step being idempotent and every transition conditional. This is enforced in
  `PaymentOutcomeApplier` (single, monotonic path for all payment facts) and tested in `FailureRecoveryIT`,
  `PaymentResilienceIT` and `WebhookIT`.
