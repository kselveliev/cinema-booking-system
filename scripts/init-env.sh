#!/usr/bin/env bash
# Generates a local .env with random secrets from .env.example. Refuses to overwrite an existing .env.
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ -f .env ]]; then
  echo ".env already exists; leaving it untouched." >&2
  exit 0
fi
rand() { openssl rand -hex "${1:-24}"; }
sed -E \
  -e "s|^(POSTGRES_PASSWORD)=.*|\1=$(rand)|" \
  -e "s|^(CATALOG_DB_PASSWORD)=.*|\1=$(rand)|" \
  -e "s|^(RESERVATION_DB_PASSWORD)=.*|\1=$(rand)|" \
  -e "s|^(NOTIFICATION_DB_PASSWORD)=.*|\1=$(rand)|" \
  -e "s|^(PAYMENT_DB_PASSWORD)=.*|\1=$(rand)|" \
  -e "s|^(JWT_SECRET)=.*|\1=$(rand 32)|" \
  -e "s|^(INTERNAL_API_TOKEN)=.*|\1=$(rand)|" \
  -e "s|^(PAYMENT_PROVIDER_API_KEY)=.*|\1=$(rand)|" \
  -e "s|^(PAYMENT_WEBHOOK_SECRET)=.*|\1=$(rand)|" \
  -e "s|^(GRAFANA_ADMIN_PASSWORD)=.*|\1=$(rand 12)|" \
  .env.example > .env
chmod 600 .env
echo "Generated .env with random local secrets."
