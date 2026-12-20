#!/usr/bin/env bash
# Stops the stack and deletes all data volumes (fresh seed on next start). Keeps .env.
set -euo pipefail
cd "$(dirname "$0")/.."
docker compose down -v
echo "Stack stopped and volumes removed. Start again with: docker compose up -d"
