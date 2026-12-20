---
name: resilience-review
description: Review remote calls (payment provider, inter-service HTTP, Redis) for timeouts, retries, circuit breakers, bulkheads, rate limits, idempotency and graceful degradation. Use when changing PaymentProviderClient, Resilience4j configuration, or adding any outbound call.
allowed-tools: Read Grep Glob
---

# Resilience review

## Instructions
For each outbound call:
1. **Timeouts**: connect timeout, per-attempt response timeout, and overall deadline. Are all three set and externalized?
2. **Retry**: is the operation idempotent or protected by an idempotency key? Are only transient errors
   retried (5xx, 429, I/O)? Is there exponential backoff with jitter? Is the maximum bounded?
3. **Circuit breaker**: are failure-rate and slow-call thresholds, minimum calls and the half-open permits configured?
   Are business errors (declines) **ignored** so they don't open the breaker?
4. **Bulkhead**: is concurrency bounded so a slow dependency cannot exhaust threads or connections?
5. **Outcome classification**: is a timeout mapped to UNKNOWN (not FAILED)? Is "not attempted"
   (breaker open, bulkhead full) distinguished from "attempted, outcome unknown"?
6. **Fallback**: is degradation safe? A fallback must never fabricate a successful payment or booking.
7. **Observability**: are metrics exposed for state, retries and rejections?

## Review criteria
- Decorator order: Retry → CircuitBreaker → RateLimiter → Bulkhead → call. Deviations need a written reason.
- No retry storms: retries × instances × concurrency stays within the provider's rate limit.
- Config lives in `application.yml` with environment overrides.

## Expected output
A per-call checklist table (✅/❌ per item), findings with fixes, and a short description of system behavior during
(a) a slow provider, (b) a provider outage, and (c) recovery.
