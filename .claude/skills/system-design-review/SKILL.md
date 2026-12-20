---
name: system-design-review
description: Review an architectural change or design proposal for the cinema booking system against its capacity targets, service ownership boundaries and documented ADRs. Use when adding a service, datastore, queue or cross-service call, or when changing data ownership.
allowed-tools: Read Grep Glob
---

# System design review

## When to use
- A change adds or removes a module, datastore, message broker, cache or external dependency.
- A change introduces a new synchronous call between services.
- Someone proposes Kafka, Kubernetes, sharding or a new database.

## Instructions
1. Read `docs/SYSTEM_DESIGN.md`, `docs/CAPACITY_ESTIMATION.md` and `docs/adr/`.
2. Identify which non-functional requirement the change serves (latency, availability, consistency, scale).
   If none, flag it as unjustified complexity.
3. Recalculate the affected numbers with Little's Law (`L = λW`) where connections, threads or concurrency change.
4. Check data ownership: does any service read or write another service's database? That is a **blocker**.
5. Check failure modes: what happens when the new dependency is slow, down or returns duplicates?
6. Check that the change is consistent with existing ADRs, or that it supersedes one with a new ADR.

## Review criteria
- Strong consistency for seat inventory is preserved (PostgreSQL only).
- No new synchronous dependency in the booking critical path without timeout, circuit breaker and fallback.
- Every new infrastructure component has an ADR with alternatives and disadvantages.
- Diagrams in `SYSTEM_DESIGN.md` are updated.

## Expected output
A Markdown report with:
- **Summary verdict**: approve, approve with changes, or reject
- **Findings**: severity (blocker, major, minor), location, explanation, recommendation
- **Capacity impact**: before and after numbers
- **Docs to update**: list of files
