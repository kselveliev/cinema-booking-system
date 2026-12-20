# ADR-0008: No Kafka, Kubernetes or sharding

- **Status:** Accepted, 2026-12-20

## Context

These technologies are often added to designs by default. [CAPACITY_ESTIMATION.md](../CAPACITY_ESTIMATION.md)
estimates about 1.2 booking writes/s at peak, about 58 read RPS at peak, under 50 GB/year of data, and about 1 domain event/s.

## Decision

- **No Kafka:** the transactional outbox with an HTTP relay delivers about 1 event/s reliably. Kafka would add a cluster,
  schema management and consumer-offset semantics without solving a problem we have.
- **No Kubernetes:** Docker Compose demonstrates health checks, resource limits and restarts locally. The services are
  stateless 12-factor apps (config from env, logs to stdout, health probes) and deploy to Kubernetes unchanged.
- **No sharding:** one PostgreSQL primary handles orders of magnitude more than 1.2 writes/s. Hot-seat contention is
  per-row and is not helped by sharding.

## When to revisit

| Trigger | Change |
|---|---|
| Sustained > 1–2k writes/s, or many consumers of booking events | Kafka + Debezium CDC from the outbox table |
| Many teams and services, autoscaling needs | Kubernetes (HPA on request rate; PodDisruptionBudgets) |
| Data beyond a single primary (TBs) or write saturation | Partition `screening_seat` by screening date first, then shard by cinema/region |
| Global latency | Regional read replicas for the catalog; bookings stay home-region |

## Consequences

Fewer moving parts and failure modes; the evolution path is documented rather than pre-built.
