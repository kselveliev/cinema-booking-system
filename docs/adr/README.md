# Architecture Decision Records

Format: [Michael Nygard's ADR template](https://cognitect.com/blog/2011/11/15/documenting-architecture-decisions)
(context, decision, consequences). An accepted ADR is not edited; a reversal gets a new ADR that supersedes it.

| ADR | Title | Status |
|---|---|---|
| [0001](0001-architecture-style.md) | Service decomposition | Accepted |
| [0002](0002-database-per-service.md) | Database per service on one PostgreSQL instance | Accepted |
| [0003](0003-seat-locking-strategy.md) | Seat locking with atomic conditional UPDATE | Accepted |
| [0004](0004-orchestrated-saga.md) | Orchestrated saga for booking and payment | Accepted |
| [0005](0005-transactional-outbox.md) | Transactional outbox with an HTTP relay | Accepted |
| [0006](0006-payment-unknown-and-reconciliation.md) | PAYMENT_UNKNOWN and reconciliation for ambiguous outcomes | Accepted |
| [0007](0007-caching-strategy.md) | Cache-aside for the catalog, never for inventory | Accepted |
| [0008](0008-no-kafka-kubernetes-sharding.md) | No Kafka, Kubernetes or sharding | Accepted |
| [0009](0009-jdbc-for-reservation-persistence.md) | JdbcClient for reservation persistence, JPA elsewhere | Accepted |
