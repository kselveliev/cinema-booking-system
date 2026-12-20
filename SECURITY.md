# Security Policy

## Scope

This repository is a portfolio and teaching project. It is not deployed for real users and processes **no real
payment data**. The mock payment provider and its failure-injection endpoints are development tools.

## Reporting a vulnerability

Please open a private security advisory on GitHub ("Security" tab → "Report a vulnerability") instead of a public
issue. Include the affected component, reproduction steps and impact. You can expect an acknowledgement within a few days.

## Security design

The threat model, implemented controls (with the tests that prove them) and known production gaps are documented in
[docs/SECURITY.md](docs/SECURITY.md).

## Handling secrets

- Never commit `.env` or real credentials. Use `./scripts/init-env.sh` to generate local secrets.
- The `dev-failure-injection` profile must never be enabled outside local development.
