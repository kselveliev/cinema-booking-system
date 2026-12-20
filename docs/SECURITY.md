# Security Design

This is a portfolio system with **no real users and no real card data**. The controls below are implemented and
tested. The "production gaps" section is explicit about what a real deployment would add.

## Threat model (STRIDE summary)

| Threat | Example | Control | Evidence |
|---|---|---|---|
| Spoofing a user | forged or expired JWT | HS256 signature + issuer + expiry validated at the gateway **and again** in each service | `GatewayIT.reservationsRequireAValidToken`, `ReservationApiIT` (401 without token) |
| Spoofing the PSP | fake "payment captured" webhook | HMAC-SHA256 over `timestamp.body`, constant-time compare, 5 min tolerance | `WebhookIT.invalidSignatureIsRejected` |
| Spoofing a service | external caller hits `/internal/**` | never routed by the gateway; `X-Internal-Token` (≥ 16 chars, constant-time); inbound token stripped at the gateway | `GatewayIT.internalApisAreNeverRouted…`, `NotificationIT.internalEndpointRequiresToken` |
| Tampering | modify someone else's reservation | ownership checked in the service from the JWT `sub`, never from the request body | `ReservationApiIT.reservationsAreVisibleOnlyToTheirOwner` |
| Tampering | SQL injection | parameterized SQL everywhere (`JdbcClient` named params, JPA); `LIKE` input escaped; only `SET LOCAL lock_timeout` is built from an **integer from configuration** | code review; `MovieSearchIT.likeWildcardsInUserInputAreMatchedLiterally` |
| Repudiation | "I never cancelled" | append-only `reservation_transition` with reason; `payment_attempt` log; correlation ids | `GET /api/v1/reservations/{id}/transitions` |
| Information disclosure | enumerate reservations | other users' reservations return **404**, not 403 | `ReservationApiIT` |
| Information disclosure | secrets or PII in logs | emails masked (`u***@example.com`); tokens, keys and JWTs never logged | Live log scan of about 43k lines: 0 JWTs, 0 secrets, 0 unmasked emails |
| Information disclosure | metrics at the edge | gateway actuator on unpublished port 8090 | `GatewayIT.actuatorIsNotExposedOnThePublicPort` |
| Denial of service | booking floods | gateway token buckets (429), bounded request size (≤ 10 seats), DB lock timeout, bulkheads, load shedding (503) | `GatewayIT.bookingBurst…`, [LOAD_TESTING.md](LOAD_TESTING.md) |
| Denial of service | seat hoarding (hold everything, never pay) | holds expire (10 min); per-user booking rate limit | `HoldExpiryJob` |
| Elevation of privilege | user calls admin API | `ROLE_ADMIN` required at the gateway and the service | `GatewayIT.adminRoutesRequireAdminRole` |
| Elevation of privilege | failure injection in production | provider admin endpoints exist **only** with profile `dev-failure-injection` **and** `provider.admin.enabled=true`; otherwise 404 | `ProductionProfileIT` |
| Cross-service data access | compromised search service reads payments | one DB role per service, `REVOKE ALL … FROM PUBLIC` | `init-databases.sh` |

## Payment data

- No card data exists anywhere. Clients send an opaque token (`tok_visa`, `tok_decline`), validated against
  `^tok_[a-z0-9_]{1,40}$`. A real integration would use the PSP's hosted fields or SDK so card data never touches these
  servers (keeps PCI DSS scope at SAQ A).
- Payment tokens, provider API keys and webhook secrets are never logged.

## Secrets

- Supplied only through environment variables. `.env` is git-ignored; `.env.example` holds placeholders.
- `scripts/init-env.sh` generates random local secrets with `openssl rand` and refuses to overwrite an existing `.env`.
- Services refuse to start with weak secrets: JWT secret ≥ 32 bytes, internal token ≥ 16 chars, provider API key ≥ 12 chars.
- The compose file uses `${VAR:?…}` so a missing secret fails fast instead of running with an empty one.

## Containers and network

- Images run as a non-root user on a JRE-only base (`eclipse-temurin:21-jre-alpine`).
- All published ports bind to `127.0.0.1`, so nothing is reachable from the LAN.
- Redis is not published to the host at all.

## Input validation

Bean Validation on every request DTO and parameter: UUIDs typed, seat count 1–10, search term ≤ 100 chars, page ≤ 1000,
size ≤ 100, idempotency key pattern, correlation-id pattern (prevents log injection). Errors are Problem Details without stack traces.

## Production gaps (deliberate, documented)

| Gap | Production approach |
|---|---|
| Shared HS256 secret; tokens minted by a dev script | OIDC identity provider, RS256/ES256 with JWKS rotation, `aud` validation |
| Static internal token for service-to-service | mTLS (service mesh or SPIFFE) or OAuth2 client credentials |
| Secrets in env vars | Vault or a cloud secret manager, rotation, no secrets in `docker inspect` |
| Swagger UI and `/v3/api-docs` enabled on every service | Disable in production (`springdoc.api-docs.enabled=false`) or put behind auth |
| Service actuators (`/actuator/prometheus`, `/actuator/circuitbreakers`) unauthenticated on service ports | Separate management port on a private network, as done for the gateway |
| No TLS inside the compose network | TLS everywhere; HSTS at the edge |
| Webhook route not rate limited | Per-source rate limit and IP allow-list for the PSP |
| Dependency scanning only in CI (OSV-Scanner) | Plus container image scanning and SBOM (CycloneDX) |
| Rate limiting fails open when Redis is down | Deliberate availability trade-off; add a local in-memory fallback limiter |

See also the repository-level [SECURITY.md](../SECURITY.md) for the reporting policy.
