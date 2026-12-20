---
name: java-code-review
description: Review Java 21 / Spring Boot 3 code in this repository for correctness, readability, idiomatic modern Java and project conventions (constructor injection, records, Clock injection, Problem Details, no money as double). Use before committing Java changes.
allowed-tools: Read Grep Glob
---

# Java code review

## Instructions
1. Get the diff (`git diff` or the files named by the user) and read the surrounding classes.
2. Check the conventions in `CLAUDE.md` ("Coding conventions").
3. Look for these defects first:
   - `@Transactional` on a private method or on a self-invoked method (the proxy is bypassed).
   - A network call inside a `@Transactional` method or `TransactionTemplate` callback.
   - Swallowed exceptions, or `catch (Exception e)` that hides an outcome.
   - `Instant.now()` / `LocalDateTime.now()` instead of the injected `Clock`.
   - Mutable static state, or `synchronized` used for cross-instance correctness.
   - Missing `@Valid` or Bean Validation on request DTOs.
   - Logging of tokens, secrets, emails or full request bodies.
4. Then readability: naming, method length, dead code, comments that state *why* rather than *what*.

## Review criteria
- Compiles under `./mvnw -q -pl :<module> -am compile`.
- Uses records for DTOs, sealed types for outcomes, and exhaustive `switch`.
- Uses constructor injection only.
- Error responses are `ProblemDetail` with correct HTTP status.

## Expected output
A list of findings with `file:line`, a severity (bug, risk or nit), a one-line explanation, and a concrete fix.
End with a short overall assessment.
