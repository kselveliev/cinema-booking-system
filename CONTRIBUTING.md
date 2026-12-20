# Contributing

## Ground rules

Read [CLAUDE.md](CLAUDE.md) first. Its non-negotiable rules apply to humans too, in particular:

1. Never hold a DB transaction or lock across a network call.
2. Every payment call carries a deterministic idempotency key; ambiguous outcomes become `PAYMENT_UNKNOWN`.
3. Seat state changes are conditional SQL with row-count checks; never decide from a cache.
4. New infrastructure needs an ADR (`docs/adr/`).
5. Report real test results only.

## Workflow

1. Branch from `main`: `feat/…`, `fix/…`, `docs/…`, `test/…`.
2. Write a test that fails without your change (concurrency claims need a concurrency test against real PostgreSQL;
   failure handling needs WireMock or fault injection).
3. Run locally:
   ```bash
   ./mvnw verify                        # unit + integration (Docker required)
   ./mvnw -Pstatic-analysis verify -DskipTests  # Checkstyle + SpotBugs
   ./scripts/validate-docs.sh           # Mermaid diagrams render, relative links resolve
   ./scripts/scan-dependencies.sh       # SBOM + OSV-Scanner; never add an ignore without a reason and expiry
   ```
4. Update the docs in the same PR: state machines and diagrams in `docs/SYSTEM_DESIGN.md`, failure behavior in
   `docs/FAILURE_SCENARIOS.md`, and `docs/IMPLEMENTATION_PLAN.md` (including unresolved issues).
5. Open a PR. CI runs build, tests, static analysis, dependency scanning (OSV-Scanner), Docker image builds and docs
   validation.

## Where code goes

Services are in `services/`, shared code in `libs/common` (no domain logic). Inside a service, put each class in its
layer package (`controller`, `service`, `repository`, `model`, `dto`, `client`, `scheduler`, `exception`, `config`,
`filter`); see "Coding conventions" in [CLAUDE.md](CLAUDE.md).

## Commit messages

[Conventional Commits](https://www.conventionalcommits.org/): `feat(reservation): …`, `fix(gateway): …`, `docs: …`,
`test(outbox): …`, `perf: …`. Explain *why* in the body, especially for concurrency and resilience changes.

## Migrations

Flyway, per service, in `services/<service>/src/main/resources/db/migration`, named `V{n}__{description}.sql`. Never edit an applied migration. Every constraint and index ships with the
table. All SQL is parameterized.

## Load tests

`./scripts/run-load-test.sh <scenario>`. When you record results in `docs/LOAD_TESTING.md`, include the environment,
the command, and failures as well as successes. Never edit numbers you did not measure.
