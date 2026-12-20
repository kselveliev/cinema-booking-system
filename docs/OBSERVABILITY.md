# Observability

Three questions drive what is measured: **Is booking correct?** (money and seats), **Is it degrading?** (dependencies,
saturation), and **What happened to booking X?** (traceability).

## Stack

| Component | Where | Notes |
|---|---|---|
| Metrics | Micrometer → `/actuator/prometheus` on every service | Gateway on management port 8090 (not public) |
| Prometheus | `http://localhost:9090` | 5 s scrape; rules in `infrastructure/prometheus/alert-rules.yml`; alerts at `/alerts` (no Alertmanager locally) |
| Grafana | `http://localhost:3001` (admin / `GRAFANA_ADMIN_PASSWORD` from `.env`) | Dashboard **Cinema Booking System**, provisioned from `infrastructure/grafana/dashboards/` |
| Logs | stdout, JSON (`json-logs` profile, logstash-logback-encoder) | Fields: `service`, `traceId`, `spanId`, `correlationId`, `level`, `logger_name`, `message` |
| Tracing | Micrometer Tracing (OTel bridge) | Trace and span ids in every log line; propagated on calls made with Spring's `RestClient.Builder` (W3C `traceparent`). No trace backend in the local stack |

## Business and correctness metrics (reservation-service)

| Metric | Type | Meaning / why it matters |
|---|---|---|
| `booking.seat.holds.active` | gauge | Seats currently HELD. Steady growth means holds are not completing or expiring |
| `booking.reservations.payment_unknown` | gauge | Reservations with an ambiguous payment. **Should return to 0** |
| `booking.reconciliation.backlog` | gauge | Payments in `UNKNOWN`, `VOID_PENDING`, `REFUND_PENDING` |
| `booking.reconciliation.stuck` | gauge | Payments that failed reconciliation repeatedly: money may be wrong, **pages** |
| `booking.outbox.backlog` / `booking.outbox.dead` | gauge | Undelivered / dead-lettered events |
| `booking.reservations.created` | counter | Accepted bookings (202) |
| `booking.reservations.conflicts` | counter | 409s: seat contention |
| `booking.reservations.outcome{outcome}` | counter | COMPLETED, FAILED, EXPIRED, … |
| `booking.payment.provider.calls{operation,outcome}` | counter | Per provider operation: success, declined, unknown, not_attempted, … |
| `booking.payment.unknown.outcomes` | counter | Ambiguous payment results (timeouts, resets) |
| `booking.saga.compensations{type}` | counter | void, refund, release |
| `booking.saga.executor.rejections` | counter | Saga executor full (work left to the recovery job) |

Gauges are refreshed from the database every 10 s (`booking.metrics-refresh-interval`). They count rows, so they are
correct across instances and restarts.

Other services: `catalog.cache.requests{result=hit|miss|error}`, `notification.events{result}`, `notification.sent`,
`notification.retries`, `notification.dead_lettered`, `notification.backlog`, `notification.dead`,
`provider.operations{operation,result}` (mock PSP).

## Resilience and platform metrics (built in)

`resilience4j_circuitbreaker_state{name}`, `…_calls_seconds{kind}`, `…_slow_call_rate`, `resilience4j_retry_calls_total{kind}`,
`resilience4j_bulkhead_available_concurrent_calls`, `resilience4j_ratelimiter_available_permissions`,
`http_server_requests_seconds` (latency histograms by uri and status), `hikaricp_connections_{active,pending}`,
`hikaricp_connections_acquire_seconds`, `jvm_gc_pause_seconds`, `spring_cloud_gateway_*`.

## Dashboard: "Cinema Booking System" (16 panels)

Top row of stat tiles (active holds, payment UNKNOWN, reconciliation backlog, outbox backlog, outbox dead, notifications dead),
then time series: reservation outcomes and conflicts, provider calls by outcome, payment breaker state, bulkhead and retry,
p95 latency per service, gateway responses by status, search cache hit/miss with the Redis breaker, saga compensations,
Hikari active and pending, notification sent/retries/backlog.

`scripts/demo-circuit-breaker.sh` shows the breaker going OPEN → HALF_OPEN → CLOSED on the breaker panel.

## Alerts (`alert-rules.yml`)

| Alert | Condition | Severity | Why |
|---|---|---|---|
| `ReservationsStuckInPaymentUnknown` | `payment_unknown > 0` for 10 m | page | A customer may be charged without a ticket |
| `ReconciliationStuck` | `reconciliation_stuck > 0` for 5 m | page | A refund or void is not converging |
| `PaymentCircuitOpen` | breaker open for 1 m | page | New bookings are being rejected |
| `HighGateway5xxRate` | > 5% for 5 m | page | User-facing errors |
| `PaymentProviderErrorRateHigh` | > 20% non-success for 5 m | ticket | Early warning before the breaker opens |
| `OutboxDeadLetters` | `outbox_dead > 0` | ticket | Confirmations not sent; replay after fixing |
| `OutboxBacklogGrowing` | backlog > 100 for 5 m | ticket | Notification service slow or down |
| `NotificationDeadLetters` | `notification_dead > 0` | ticket | Emails failing permanently |

Alerts are symptom-based (customer impact, money at risk). Causes such as CPU are for dashboards, not pages.

## Tracing a booking

1. The client (or gateway) sets `X-Correlation-Id`. It is echoed on the response, put in the logging MDC on every service, and
   propagated on outgoing calls (`CorrelationIdPropagatingInterceptor`), including the outbox relay to notifications.
2. Log search: `docker compose logs | grep <correlationId>`.
3. State history: `GET /api/v1/reservations/{id}/transitions` gives every transition with its reason (for example
   `payment authorized (webhook payment.authorized)` vs `(reconciliation)` vs `(authorize response)`).
4. Provider side: `payment_attempt` rows (operation, idempotency key, outcome, latency) in `reservation_db`.

## Health checks

| Probe | Includes | Excludes (deliberately) |
|---|---|---|
| liveness | process state | dependencies: a DB outage must not cause restart loops |
| readiness (search) | readiness state + `db` | **Redis**: the cache is optional, losing it must not drain the fleet |
| readiness (reservation) | readiness state + `db` | the payment provider: its outage is handled by the breaker, not by de-registering |
| readiness (notification, mock provider, gateway) | readiness state (Spring default) | n/a. Gap: notification should add `db` |

## What is not done (production gaps)

No log aggregation backend (Loki or ELK), no trace backend (Tempo or Jaeger), no Alertmanager routing, no SLO burn-rate
alerts. The instrumentation is in place for all of them.
