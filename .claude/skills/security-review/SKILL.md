---
name: security-review
description: Security review of this repository covering authentication, authorization and ownership checks, input validation, SQL injection, webhook signature verification, secret handling, logging of sensitive data and exposure of dev-only endpoints. Use before publishing or when touching security-relevant code.
allowed-tools: Read Grep Glob
---

# Security review

## Instructions
Check each item and cite file:line evidence:
1. **AuthN**: JWT validated at the gateway **and** at the services (issuer, expiry, algorithm pinned to HS256).
2. **AuthZ**: reservation read and cancel check `reservation.userId == token.sub`. Admin endpoints require `ROLE_ADMIN`.
3. **Input**: Bean Validation on all request bodies and parameters, with size limits on lists (seat count) and strings.
4. **Injection**: no string-built SQL. Grep for `"SELECT` / `+ "` patterns in repositories.
5. **Webhooks**: HMAC-SHA256 over `timestamp.body`, constant-time compare, replay window, dedupe by event ID.
6. **Secrets**: none committed (`git grep -i "secret\|password\|token"`), `.env` ignored, compose uses `${VAR}`.
7. **Logging**: no tokens, secrets, full emails or payment data in logs. Correlation IDs are sanitized.
8. **Dev endpoints**: `/admin/failure-mode` exists only under profile `dev-failure-injection`, and `/internal/**`
   requires the internal token and is not routed by the gateway.
9. **Rate limiting**: present at the gateway, and it returns 429 with Problem Details.
10. **Dependencies**: known CVEs (OSV-Scanner in CI).

## Expected output
A table of findings (ID, severity, CWE where applicable, evidence, fix), a section on accepted risks
(demo limitations), and the edits that should go into `SECURITY.md` / `docs/SECURITY.md`.
