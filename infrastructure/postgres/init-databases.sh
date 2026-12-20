#!/usr/bin/env bash
# Runs once on first container start (docker-entrypoint-initdb.d).
# Creates one database and one login role per service. Each role owns only its own database, and
# PUBLIC is revoked, so a service cannot connect to another service's database.
set -euo pipefail

create_db() {
  local db="$1" role="$2" password="$3"
  if [[ -z "$password" ]]; then
    echo "Missing password for role $role" >&2
    exit 1
  fi
  psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres \
       -v role="$role" -v db="$db" -v pwd="$password" <<'SQL'
CREATE ROLE :"role" LOGIN PASSWORD :'pwd';
CREATE DATABASE :"db" OWNER :"role";
REVOKE ALL ON DATABASE :"db" FROM PUBLIC;
GRANT CONNECT, TEMPORARY ON DATABASE :"db" TO :"role";
SQL
  psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$db" -v role="$role" <<'SQL'
ALTER SCHEMA public OWNER TO :"role";
REVOKE ALL ON SCHEMA public FROM PUBLIC;
SQL
}

create_db catalog_db      catalog_svc      "${CATALOG_DB_PASSWORD:-}"
create_db reservation_db  reservation_svc  "${RESERVATION_DB_PASSWORD:-}"
create_db notification_db notification_svc "${NOTIFICATION_DB_PASSWORD:-}"
create_db payment_db      payment_svc      "${PAYMENT_DB_PASSWORD:-}"

# pg_trgm accelerates ILIKE '%term%' movie search (trusted extension; created by superuser for simplicity).
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname catalog_db -c "CREATE EXTENSION IF NOT EXISTS pg_trgm;"
echo "Per-service databases created."
