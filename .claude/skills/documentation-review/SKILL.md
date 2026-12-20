---
name: documentation-review
description: Verify that README, docs/*.md, ADRs and Mermaid diagrams match the actual implementation (state names, endpoints, configuration keys, ports, table names) and that GitHub will render the Mermaid diagrams. Use after code changes and before publishing.
allowed-tools: Read Grep Glob Bash(npx -y @mermaid-js/mermaid-cli *)
---

# Documentation review

## Instructions
1. Extract the facts from the code:
   - State enums (`ReservationStatus`, `PaymentStatus`) and their transition tables.
   - REST endpoints (`@GetMapping`/`@PostMapping`) and status codes.
   - Config keys in `application.yml` and ports in `docker-compose.yml`.
   - Table names in Flyway migrations.
2. Grep the docs for each fact and flag mismatches: renamed states, missing endpoints, stale config keys.
3. Check that every Mermaid diagram parses. Extract the blocks and render them with mermaid-cli, or run the
   `docs` CI job locally (`scripts/validate-docs.sh`).
4. Check relative links resolve, and that numbers presented as measurements come from `docs/LOAD_TESTING.md`.

## Review criteria
- The state diagrams list exactly the enum values and allowed transitions.
- Sequence diagrams name real classes and endpoints.
- No claim of a passed test or a measured number without evidence.

## Expected output
A mismatch table (doc location, claim, code reality, fix) plus a list of diagrams that failed to parse.
