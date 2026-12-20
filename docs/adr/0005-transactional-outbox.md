# ADR-0005: Transactional outbox with an HTTP relay

- **Status:** Accepted, 2026-12-20

## Context

After a booking completes, a confirmation must be sent. Writing the state and calling the notification service
separately (a dual write) loses the notification if the process dies between them, or sends it for a booking that rolled back.

## Decision

The event is inserted into `outbox_event` **in the same transaction** as the `COMPLETED` transition. A relay
(`OutboxPublisher`) claims batches with `FOR UPDATE SKIP LOCKED` and a lease, commits, POSTs to the notification
service **outside** any transaction, then marks the row delivered (owner-guarded) or schedules a retry with
exponential backoff. After 10 attempts the row becomes `DEAD`, alerted on and replayable. The consumer deduplicates by
`eventId` (`processed_event`, same transaction as creating the notification).

Rejected: Kafka with Debezium CDC. It's the textbook scale-out version, but adds two systems to operate for about 1 event/s
([ADR-0008](0008-no-kafka-kubernetes-sharding.md)).

## Consequences

- At-least-once delivery, exactly-once effect (dedupe). Ordering is per relay batch only, which is fine because events are
  independent per reservation.
- Verified: `OutboxIT` (outage → DEAD → replay; crashed relay's lease expires → redelivered; stale owner cannot
  overwrite), `NotificationIT` (duplicate delivery → one notification).
- Polling adds up to 500 ms latency to notifications, which is acceptable.
