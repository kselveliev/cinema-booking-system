# Implementation Plan & Progress

Status legend: `[x]` done and verified · `[~]` partially done · `[ ]` not started

| # | Phase | Status | Verification |
|---|---|---|---|
| 1 | Requirements, capacity estimation, architecture | [x] | [CAPACITY_ESTIMATION.md](CAPACITY_ESTIMATION.md), [SYSTEM_DESIGN.md](SYSTEM_DESIGN.md) |
| 2 | Repository initialization, Claude Code configuration | [x] | Parent POM (Boot 3.5.16, Cloud 2025.0.3), Maven wrapper, `common`, CLAUDE.md, 11 skills, 6 agents (front matter checked against the Claude Code docs) |
| 3 | Database schema and infrastructure | [x] | Flyway per service; 4 DBs and roles with `PUBLIC` revoked; Compose stack with health checks, all services healthy |
| 4 | Movie Search Service | [x] | `MovieSearchIT` (6): cache, LIKE escaping, stale fallback, 503, Redis down |
| 5 | Reservation Service and concurrency handling | [x] | `ReservationApiIT` (7), `SeatConcurrencyIT` (3, including a 100-thread race) |
| 6 | Mock Payment Provider | [x] | `ProviderIT` (10), `ProductionProfileIT` (1) |
| 7 | Saga and compensation | [x] | `FailureRecoveryIT` (6), `WebhookIT` (5) |
| 8 | Resilience patterns | [x] | `PaymentResilienceIT` (7): retry, breaker open and recovery, bulkhead, timeouts |
| 9 | Transactional outbox and notifications | [x] | `OutboxIT` (2), `NotificationIT` (4) |
| 10 | Observability | [x] | Prometheus scraping 5/5 targets; 8 alert rules loaded; 16-panel Grafana dashboard provisioned |
| 11 | Integration and concurrency tests | [x] | `./mvnw clean verify`: **64 integration + 57 unit tests, 0 failures** (2026-12-20) |
| 12 | Load testing | [x] | k6 via Docker; all runs recorded, including failures; 5 findings fixed ([LOAD_TESTING.md](LOAD_TESTING.md)) |
| 13 | Documentation and architectural review | [x] | 13 docs + 9 ADRs; 16 Mermaid diagrams render; links and anchors checked (`scripts/validate-docs.sh`) |
| 14 | Security review | [x] | [SECURITY.md](SECURITY.md); log scan clean; gateway actuator fix; SpotBugs (Medium) 0; dependency CVEs patched (SBOM + OSV: 0 open, 4 documented not-applicable) |
| 15 | GitHub publication | [ ] | Waiting for the owner's confirmation of account, visibility and repository name |

## Defects found by verification (all fixed)

| Found by | Defect | Fix |
|---|---|---|
| `ProviderIT` | JPA insert not flushed before a JDBC insert with a FK to it | `saveAndFlush` |
| `OutboxIT` | Outbox lease `Duration` truncated to whole seconds | millisecond precision |
| k6 contention | DB pool exhaustion returned **500** | 503 + `Retry-After` (reservation and search) |
| k6 throughput | Rate limiter with zero wait delayed sagas by 5 s | 500 ms permit wait |
| k6 throughput | Count-based breaker window opened on a single GC pause | 10 s time-based window |
| k6 throughput | SerialGC (JVM ergonomics) full GC froze the provider for 3.4 s | G1 in images |
| Live demo | Webhooks resolved "lost response" before the reconciler could be demonstrated | `LOST_RESPONSE` also delays webhooks |
| API docs review | Load test and demo used `?q=` (ignored); search numbers were invalid | `?name=`; re-measured; correction recorded |
| Security review | Gateway `/actuator/prometheus` reachable on the public port | management port 8090 |
| OSV + SBOM | 58 known CVEs in transitive dependencies (Jackson, Netty, Tomcat, pgjdbc, …) | patch-level overrides in the parent POM |
| OSV setup | Scanning `pom.xml` silently skipped modules depending on the SNAPSHOT `common` | scan a Maven-generated CycloneDX SBOM instead |

## Unresolved issues

| # | Issue | Impact | Suggested next step |
|---|---|---|---|
| 1 | **No open-source Spring Framework 6.2.x fix exists for four advisories** (latest OSS 6.2 is 6.2.19, which Boot 3.5.16 uses). Four Spring Framework advisories (CVE-2026-59281, -47892, -47890, -47884) are fixed only in 7.0.9+. Each was assessed as not applicable (see `osv-scanner.toml`, ignores expire 2027-03-31) | Further 6.2 CVEs may also go unfixed in open source | Migrate to Spring Boot 4 / Framework 7 / Spring Cloud 2025.1 (Jackson 3, springdoc 3, Testcontainers 2) |
| 2 | Cold-start load tests on the 4 GB Docker VM show multi-second tails and shedding | Laptop numbers only | Re-run with 6–8 GB Docker memory; run in a cloud environment |
| 3 | Gateway rate limiter adds about 300 ms per request while Redis is down (fails open after a timeout each time) | Latency during Redis outages | Circuit breaker around the rate limiter, or an in-memory fallback limiter |
| 4 | Single PostgreSQL instance, no HA or replicas | Single point of failure | Managed PostgreSQL with a synchronous standby and PITR |
| 5 | HS256 shared-secret JWT minted by a dev script; static internal token | Demo-grade authentication | OIDC provider with RS256/JWKS; mTLS between services |
| 6 | Inventory seeded deterministically in two databases instead of provisioned by events | Catalog and inventory can drift if edited separately | `ScreeningScheduled` event from catalog, via outbox |
| 7 | Notification readiness does not include its DB | May receive traffic while its DB is down (outbox retries cover it) | Add `db` to its readiness group |
| 8 | Swagger UI and service actuators enabled on service ports | Information exposure if ports were public (they bind to 127.0.0.1) | Disable in production profile; management port on all services |
| 9 | No multi-instance or soak test | Lease and `SKIP LOCKED` paths are covered by tests, not by multi-instance load | Run 2+ reservation instances under k6 |
| 10 | Repository lives in an iCloud-synced folder (`~/Documents`); iCloud created conflict copies ("… 2.class") in `target/` once | Broken builds; risk to `.git` | Move the working copy outside iCloud-synced folders |
| 11 | No license chosen | Others cannot legally reuse the code | Owner to choose (for example MIT or Apache-2.0) |
