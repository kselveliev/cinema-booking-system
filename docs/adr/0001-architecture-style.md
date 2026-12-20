# ADR-0001: Service decomposition

- **Status:** Accepted, 2026-12-20

## Context

The system must demonstrate production reasoning about consistency, failure and scale. The domain has parts with very
different consistency and load profiles: a read-heavy catalog that tolerates staleness, a write path whose correctness
is absolute (seats, money), and side effects (email) that must be reliable but may lag. A modular monolith would serve
the measured load ([capacity](../CAPACITY_ESTIMATION.md)) perfectly well.

## Decision

Split along **consistency boundaries**, not entities:

- `movie-search-service`: catalog reads, cacheable, eventually consistent.
- `reservation-service`: everything that must be strongly consistent together. Seat inventory, reservation and
  payment state live in **one** service and **one** database, so the critical invariants are single-database
  transactions, never distributed ones.
- `notification-service`: asynchronous, at-least-once side effects.
- `mock-payment-provider`: stands in for a third party, with its own database, and is deliberately unreliable.
- `api-gateway`: cross-cutting edge concerns.

## Consequences

- Positive: the hardest invariant (no double booking) never crosses a network boundary. Read load scales and fails
  independently of booking.
- Negative: more deployables, network hops (the seat map is a proxied call), and data duplicated across catalog
  and inventory (deterministic seed ids; production would use a `ScreeningScheduled` event).
- Honest note: at 1.2 writes/s at peak, a modular monolith with the same internal boundaries would be the cheaper
  production choice. The service split is justified here by the portfolio goal of demonstrating cross-service
  failure handling. The boundaries are drawn so that merging them would be mechanical.
